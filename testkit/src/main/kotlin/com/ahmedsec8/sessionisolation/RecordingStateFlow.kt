package com.ahmedsec8.sessionisolation

import com.ahmedsec8.sessionisolation.TraceEvent.CommitRejected
import com.ahmedsec8.sessionisolation.TraceEvent.StateCommitted
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicInteger

/**
 * Records writes, not emissions.
 *
 * StateFlow is conflated: a collector may never see a value that is replaced quickly. Every way of writing to a
 * [MutableStateFlow] ends in [value], [compareAndSet], [emit] or [tryEmit], so recording there cannot skip one.
 * The write and its record share the recorder's lock, so the trace order is the real write order.
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class RecordingStateFlow<S : Any>(
    private val delegate: MutableStateFlow<S>,
    private val recorder: TraceRecorder,
    private val look: (S) -> Shown,
) : MutableStateFlow<S> by delegate {

    /** Runs on the writing thread before a write lands. The app may hold locks of its own; the recorder holds none. */
    @Volatile
    var beforeWrite: ((String) -> Unit)? = null

    /** Runs on the writing thread after a write has landed and been recorded. */
    @Volatile
    var afterWrite: ((String) -> Unit)? = null

    init {
        recordCommit(look(delegate.value), changed = true)
    }

    override var value: S
        get() = delegate.value
        set(next) {
            val shown = look(next)
            beforeWrite?.invoke(shown.text)
            recorder.atomically {
                val changed = look(delegate.value) != shown
                delegate.value = next
                recordCommit(shown, changed)
            }
            afterWrite?.invoke(shown.text)
        }

    override fun compareAndSet(expect: S, update: S): Boolean {
        val shown = look(update)
        beforeWrite?.invoke(shown.text)
        val landed = recorder.atomically {
            val changed = look(delegate.value) != shown
            val accepted = delegate.compareAndSet(expect, update)
            if (accepted) recordCommit(shown, changed) else recorder.record(CommitRejected(shown.text, recorder.markersIn(shown.text)))
            accepted
        }
        if (landed) afterWrite?.invoke(shown.text)
        return landed
    }

    override suspend fun emit(value: S) {
        this.value = value
    }

    override fun tryEmit(value: S): Boolean {
        this.value = value
        return true
    }

    private fun recordCommit(shown: Shown, changed: Boolean) {
        recorder.record(StateCommitted(shown.text, recorder.markersIn(shown.text), changed, shown.waiting, shown.error))
    }
}

/** What the adapter says a user could see of a state. Two states that look the same count as the same. */
internal data class Shown(val text: String, val waiting: Boolean?, val error: Boolean?)

/**
 * Sits underneath [RecordingStateFlow] and counts the writes that really reached the state.
 *
 * The recorder numbers its own events, so it cannot notice one that it never recorded. This count can.
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class CountedStateFlow<S : Any>(private val delegate: MutableStateFlow<S>) : MutableStateFlow<S> by delegate {
    private val count = AtomicInteger(1) // the initial value

    val writes: Int get() = count.get()

    override var value: S
        get() = delegate.value
        set(next) {
            delegate.value = next
            count.incrementAndGet()
        }

    override fun compareAndSet(expect: S, update: S): Boolean =
        delegate.compareAndSet(expect, update).also { accepted -> if (accepted) count.incrementAndGet() }

    override suspend fun emit(value: S) {
        this.value = value
    }

    override fun tryEmit(value: S): Boolean {
        this.value = value
        return true
    }
}
