package com.ahmedsec8.sessionisolation

import com.ahmedsec8.sessionisolation.TraceEvent.HandlerChecked
import com.ahmedsec8.sessionisolation.TraceEvent.RequestReceived
import com.ahmedsec8.sessionisolation.TraceEvent.ResponseAbandoned
import com.ahmedsec8.sessionisolation.TraceEvent.ResponseDelivered
import com.ahmedsec8.sessionisolation.TraceEvent.ResponseReleased
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * A fake server that answers only when the driver says so.
 *
 * Like a real server it decides whose data to return from the token it is given. Each answer is a unique marker
 * bound to that token's session, so ownership never depends on app code or on timing.
 */
public class ControlledBackend internal constructor(
    private val recorder: TraceRecorder,
    private val mode: DeliveryMode,
    private val isRoot: (Job) -> Boolean,
    private val isCollector: (Job) -> Boolean,
) {
    private class Pending(
        val id: Int,
        val generation: Int,
        val marker: String,
        val caller: Job,
        val handlers: List<Job>?,
    ) {
        var continuation: Continuation<Unit>? = null
        var released = false
        var failure: SyntheticFailure? = null
    }

    private val lock = Any()
    private val generationByToken = mutableMapOf<String, Int>()
    private val requests = mutableListOf<Pending>()

    /**
     * Suspends until the driver releases the answer for [token], then returns its synthetic payload.
     *
     * @throws SyntheticFailure if the driver decided that this request fails.
     */
    public suspend fun respond(token: String): String {
        val request = open(token, currentCoroutineContext().job)
        try {
            when (mode) {
                DeliveryMode.SURVIVES_CANCELLATION -> suspendCoroutine<Unit> { park(request, it) }
                DeliveryMode.HONOURS_CANCELLATION -> suspendCancellableCoroutine<Unit> { park(request, it) }
            }
        } catch (stopped: CancellationException) {
            val timedOut = generateSequence<Throwable>(stopped) { it.cause }.any { it is TimeoutCancellationException }
            recorder.record(ResponseAbandoned(request.id, cancelled = !timedOut))
            throw stopped
        }
        val failure = request.failure
        // An app that has stopped waiting discards the answer because of its age, not because of whose it is.
        recorder.record(if (hasTimedOut()) ResponseAbandoned(request.id) else ResponseDelivered(request.id, failure?.marker))
        if (failure != null) throw failure
        return request.marker
    }

    private suspend fun hasTimedOut(): Boolean = try {
        currentCoroutineContext().ensureActive()
        false
    } catch (_: TimeoutCancellationException) {
        true
    } catch (_: CancellationException) {
        false
    }

    internal fun register(login: SyntheticLogin, generation: Int) = synchronized(lock) {
        generationByToken[login.token] = generation
    }

    internal fun unreleased(): List<Int> = synchronized(lock) { requests.filter { !it.released }.map { it.id } }

    internal fun unreleasedExceptOf(generation: Int?): List<Int> = synchronized(lock) {
        requests.filter { !it.released && it.generation != generation }.map { it.id }
    }

    /** The answers to [generation]'s requests from number [firstId] on. */
    internal fun markersSince(firstId: Int, generation: Int): List<String> = synchronized(lock) {
        requests.filter { it.id >= firstId && it.generation == generation }.map { it.marker }
    }

    internal fun release(id: Int, failing: Boolean = false) {
        val request = synchronized(lock) { requests.first { it.id == id } }
        val failure = if (failing) SyntheticFailure("[err:s${request.generation}:r$id]") else null
        failure?.let { recorder.registerResponse(it.marker) }
        recorder.record(ResponseReleased(id, failure?.marker))
        val waiting = synchronized(lock) {
            request.failure = failure
            request.released = true
            request.continuation
        }
        waiting?.resume(Unit)
    }

    /** Whether the app has asked from a coroutine that nobody follows, such as one of a viewModelScope that was not named. */
    internal val askedFromOutside: Boolean get() = synchronized(lock) { requests.any { it.handlers == null } }

    internal fun handlersFinished(ids: List<Int>): Boolean = synchronized(lock) {
        requests.filter { it.id in ids }.all { it.isHandled }
    }

    /**
     * Whether the app is done with the answer. A request that is made inside of a collector is never "over" together with
     * the collector: what counts is that everything it started for this request has ended.
     */
    private val Pending.isHandled: Boolean get() = handlers != null && handlers.all { it.isCompleted || isCollector(it) }

    /** Every coroutine that can do nothing before the driver releases an answer: those that asked, and their parents. */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun waitingCoroutines(): Set<Job> = synchronized(lock) { requests.filter { !it.released }.map { it.caller } }
        .flatMap { caller -> generateSequence(caller) { it.parent } }.toSet()

    internal fun recordHandlerStates() {
        val handlers = synchronized(lock) { requests.associate { it.id to it.isHandled } }
        for ((id, handled) in handlers) recorder.record(HandlerChecked(id, handled))
    }

    private fun open(token: String, caller: Job): Pending = recorder.atomically {
        synchronized(lock) {
            val generation = requireNotNull(generationByToken[token]) {
                "The app sent a token that no synthetic login issued"
            }
            val id = requests.size + 1
            val request = Pending(id, generation, "[syn:s$generation:r$id]", caller, coroutinesAround(caller))
            requests += request
            recorder.registerResponse(request.marker)
            recorder.record(RequestReceived(id, generation, request.marker))
            request
        }
    }

    private fun park(request: Pending, continuation: Continuation<Unit>) {
        val alreadyReleased = synchronized(lock) {
            request.continuation = continuation
            request.released
        }
        if (alreadyReleased) continuation.resume(Unit)
    }

    /**
     * Every coroutine that led to this request, or null if the outermost one was launched in a scope that nobody follows.
     * Only when all of them have ended is the app done with the response, including work after a dispatcher switch.
     * They are noted now, because a coroutine forgets its parent when it ends.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun coroutinesAround(caller: Job): List<Job>? {
        val all = generateSequence(caller) { it.parent }.toList()
        val root = all.indexOfFirst(isRoot)
        return if (root < 0) null else all.take(root).filter { it is CoroutineScope }
    }
}

/** What a failing request throws. [marker] identifies the request; an app that shows the message shows whose error it is. */
public class SyntheticFailure internal constructor(public val marker: String) : IOException("synthetic failure $marker")
