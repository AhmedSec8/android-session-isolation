package com.ahmedsec8.sessionisolation

import com.ahmedsec8.sessionisolation.TraceEvent.AppFailure
import com.ahmedsec8.sessionisolation.TraceEvent.Checkpoint
import com.ahmedsec8.sessionisolation.TraceEvent.RecordingClosed
import com.ahmedsec8.sessionisolation.TraceEvent.WindowClosed
import com.ahmedsec8.sessionisolation.TraceEvent.WindowOpened
import com.ahmedsec8.sessionisolation.TraceEvent.WorkChecked
import com.ahmedsec8.sessionisolation.TraceEvent.SessionEnded
import com.ahmedsec8.sessionisolation.TraceEvent.SessionStarted
import com.ahmedsec8.sessionisolation.TraceEvent.SignOutPaused
import com.ahmedsec8.sessionisolation.TraceEvent.SignOutResumed
import com.ahmedsec8.sessionisolation.TraceEvent.SignOutStarted
import com.ahmedsec8.sessionisolation.TraceEvent.Step
import com.ahmedsec8.sessionisolation.TraceEvent.SwitchAttempted
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Drives an app's session code through one [Scenario] and returns what was observed.
 *
 * There are no sleeps: time is virtual and every response waits behind an explicit gate. The driver assigns its own
 * session numbers, so nothing in the trace relies on the app's idea of who is signed in.
 *
 * Runs in local JVM tests, not on a device: the two-thread scenarios ask the JVM who owns a lock.
 *
 * While it runs, [Dispatchers.Main] is the virtual [TestEnvironment.dispatcher]. Afterwards it is what it was without a test.
 *
 * @param settleBudget virtual time the app gets to react to each step.
 */
@OptIn(ExperimentalCoroutinesApi::class)
public class SessionIsolationCheck<S : Any>(
    private val settleBudget: Duration = 30.seconds,
    private val factory: SubjectFactory<S>,
) {
    /** @param attempt which ordering to use, from 1 to [Scenario.attempts]. */
    public fun run(
        scenario: Scenario,
        delivery: DeliveryMode = DeliveryMode.SURVIVES_CANCELLATION,
        attempt: Int = 1,
    ): Trace {
        require(attempt in 1..scenario.attempts) { "$scenario has ${scenario.attempts} attempt(s), not $attempt" }
        try {
            return ScenarioRun(scenario, delivery, attempt, settleBudget, factory).execute()
        } finally {
            Dispatchers.resetMain()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class ScenarioRun<S : Any>(
    private val scenario: Scenario,
    private val delivery: DeliveryMode,
    private val attempt: Int,
    private val settleBudget: Duration,
    factory: SubjectFactory<S>,
) : TestEnvironment<S> {
    private val recorder = TraceRecorder()
    private val scheduler = TestCoroutineScheduler()
    private val job = SupervisorJob()

    /** [job], and those of the scopes that the app has made itself. Two threads can sign in, and so add one. */
    private val roots = CopyOnWriteArraySet(listOf<Job>(job))

    private val virtual = StandardTestDispatcher(scheduler)

    override val dispatcher: VirtualTimeDispatcher = VirtualTimeDispatcher(virtual)
    override val backgroundDispatcher: BackgroundDispatcher = BackgroundDispatcher(virtual)
    override val scope: CoroutineScope =
        CoroutineScope(job + dispatcher + CoroutineExceptionHandler { _, failure -> recordFailure(failure) })
    override val backend: ControlledBackend = ControlledBackend(recorder, delivery, roots::contains) { it.belongsToCollector() }

    init {
        Dispatchers.setMain(dispatcher) // before the app makes anything that works there
    }

    private lateinit var written: CountedStateFlow<S>
    private lateinit var state: RecordingStateFlow<S>
    private lateinit var look: (S) -> Shown
    private val subject: SessionSubject<S> = factory.create(this)
    private var held: List<Int> = emptyList()

    @Volatile
    private var session = 0

    /** Coroutines the app may keep for as long as it lives or a session lasts, such as collectors. They are trusted. */
    private var longLived: Set<Job> = emptySet()

    /** Work on real threads that did not end in time. Waiting for it at every step would not help. */
    private var notWaitedFor: Set<Job> = emptySet()

    init {
        check(::state.isInitialized) { "The subject must publish through TestEnvironment.stateFlow()" }
    }

    override fun stateFlow(
        initial: S,
        isWaiting: ((S) -> Boolean)?,
        showsError: ((S) -> Boolean)?,
        render: (S) -> String,
    ): MutableStateFlow<S> {
        check(!::state.isInitialized) { "TestEnvironment.stateFlow() may be called once per subject" }
        look = { Shown(render(it), isWaiting?.invoke(it), showsError?.invoke(it)) }
        written = CountedStateFlow(MutableStateFlow(initial))
        state = RecordingStateFlow(written, recorder, look)
        return state
    }

    override fun follow(scope: CoroutineScope) {
        roots += scope.coroutineContext.job
    }

    fun execute(): Trace {
        // A scope of the app's own does not have our handler, and a crash in it must not go unnoticed either.
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, failure -> recordFailure(failure) }
        try {
            return observe()
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    private fun observe(): Trace {
        try {
            openFirstSession()
            play()
            backend.recordHandlerStates()
            checkWork()
        } catch (failure: Exception) {
            recordFailure(failure)
        }
        val entries = recorder.atomically {
            recorder.record(RecordingClosed(written.writes))
            recorder.snapshot()
        }
        roots.forEach { it.cancel() }
        return Trace(scenario, delivery, entries, attempt)
    }

    private fun play() {
        if (scenario == Scenario.SINGLE_SESSION) return failAndRecover()
        holdRefresh()
        when (scenario) {
            Scenario.AFTER_NEXT_LOAD, Scenario.SAME_USER_AFTER_LOAD, Scenario.OLD_REQUEST_FAILS -> {
                signOut()
                openSession(nextUser)
                load("The next session loads its data")
                deliverOldResponses(failing = scenario == Scenario.OLD_REQUEST_FAILS)
                leaveAlone()
            }
            Scenario.BEFORE_NEXT_LOAD, Scenario.SAME_USER_BEFORE_LOAD -> {
                signOut()
                openSession(nextUser)
                deliverOldResponses()
                leaveAlone()
            }
            Scenario.NEXT_LOAD_PENDING -> {
                signOut()
                openSession(nextUser)
                step("The next session asks for its data; the backend has not answered yet")
                subject.requestData()
                settle()
                checkpoint()
                deliverOldResponses()
                step("The next session gets its answer")
                answerEverythingExceptHeld()
                checkpoint()
                leaveAlone()
            }
            Scenario.WHILE_SIGNED_OUT -> {
                signOut()
                deliverOldResponses()
                leaveAlone()
                openSession(nextUser)
            }
            Scenario.RAPID_SWITCHES -> {
                signOut()
                openSession(OTHER_USER)
                holdRefresh()
                signOut()
                openSession(FIRST_USER)
                load("The third session loads its data")
                if (attempt == 2) held = held.reversed()
                deliverOldResponses()
                leaveAlone()
            }
            Scenario.UPDATE_BEFORE_SIGN_OUT -> {
                step("The response arrives while its session is still active")
                held = emptyList()
                answerEverythingExceptHeld()
                checkpoint()
                return signOut()
            }
            Scenario.DURING_RESPONSE_WRITE -> switchDuringResponseWrite()
            Scenario.BEFORE_SIGN_OUT_WRITE -> respondDuringSignOut(PausePoint.BEFORE_WRITE)
            Scenario.AFTER_SIGN_OUT_WRITE -> respondDuringSignOut(PausePoint.AFTER_WRITE)
            Scenario.DURING_PROCESSING -> {
                step("The response arrives in time; the user signs out before the app is done with it")
                var seen = dispatcher.handedOver
                held.forEach { backend.release(it) }
                held = emptyList()
                scheduler.runCurrent()
                repeat(attempt - 1) {
                    // One step further: until background work has returned something, and what follows from it has begun.
                    if (dispatcher.handedOver == seen && onRealThreads().isNotEmpty()) waitFor(REAL_WORK_LIMIT) { dispatcher.handedOver > seen }
                    if (dispatcher.handedOver > seen) seen = dispatcher.handedOver else scheduler.advanceTimeBy(1.milliseconds)
                    scheduler.runCurrent()
                }
                recorder.record(SignOutStarted(session))
                subject.signOut()
                finishSignOut()
                openSession(nextUser)
            }
            Scenario.SINGLE_SESSION -> error("Handled above")
        }
        // An error can make an app fall back on something it has kept, so this comes before anything new is loaded.
        step("The current session asks again and gets an error, to bring out anything the old response left behind")
        failEverything()
        load("The current session loads again")
    }

    /** Asks for data. The backend stays down until the app stops trying, however long it waits between its attempts. */
    private fun failEverything() {
        subject.requestData()
        settle()
        checkpoint()
        repeat(MAX_FOLLOW_UPS) {
            if (backend.unreleased().isEmpty() && unfinishedWork().isEmpty()) return@repeat
            backend.unreleased().forEach { backend.release(it, failing = true) }
            settle()
        }
        checkWork()
        checkpoint()
    }

    /** Ends with session 1 showing its own data. */
    private fun openFirstSession() {
        step("$FIRST_USER signs in (session $FIRST)")
        startSession(FIRST, FIRST_USER)
        settle()
        longLived = runningCoroutines().onTestDispatcher()
        checkpoint()
        load("Session $FIRST loads its data")
    }

    private fun holdRefresh() {
        step("Session $session asks for its data; the backend holds the response")
        subject.requestData()
        settle()
        held = backend.unreleased()
    }

    private fun failAndRecover() {
        step("The same session asks again; every answer is an error until the app stops trying")
        failEverything()

        step("The same session tries again and succeeds")
        subject.requestData()
        settle()
        checkpoint()
        answerEverythingExceptHeld()
        checkpoint()
    }

    private fun signOut() {
        step("The user of session $session signs out")
        recorder.record(SignOutStarted(session))
        subject.signOut()
        finishSignOut()
    }

    private fun finishSignOut() {
        settle()
        recorder.record(SessionEnded(session))
        checkpoint()
    }

    private fun openSession(user: String) {
        step("$user signs in (session ${session + 1})")
        val runningBefore = runningCoroutines()
        startSession(session + 1, user)
        longLived += (runningCoroutines() - runningBefore).onTestDispatcher()
        settle()
        checkpoint()
    }

    private fun startSession(generation: Int, user: String) {
        val login = SyntheticLogin(user, token = "synthetic-token-$generation")
        session = generation
        backend.register(login, generation)
        recorder.registerUser(user)
        recorder.record(SessionStarted(generation, user))
        subject.signIn(login)
    }

    private fun load(description: String) {
        step(description)
        subject.requestData()
        settle()
        checkpoint()
        answerEverythingExceptHeld()
        checkpoint()
    }

    /** Releases the held responses, one after the other, while nothing else is going on. */
    private fun deliverOldResponses(failing: Boolean = false) {
        step(if (failing) "The held request of an ended session fails" else "Held responses of ended sessions arrive")
        val active = if (scenario == Scenario.WHILE_SIGNED_OUT) null else session
        val late = held
        held = emptyList()
        for (request in late) {
            arrive { backend.release(request, failing) }
            repeat(MAX_FOLLOW_UPS) {
                val followUps = backend.unreleasedExceptOf(active) - late.toSet()
                if (followUps.isNotEmpty()) arrive { followUps.forEach { backend.release(it, failing) } }
            }
        }
        checkpoint()
    }

    /**
     * No virtual time passes while an old answer arrives, so none of the app's timers can fire. Whatever changes in that
     * window was changed by the answer, whether or not its marker can be recognised.
     */
    private fun arrive(release: () -> Unit) {
        window(WindowKind.OLD_RESPONSE) {
            release()
            scheduler.runCurrent()
            repeat(MAX_FOLLOW_UPS) { if (!waitForRealThreads()) return@window }
        }
        window(WindowKind.IDLE) { settle() }
    }

    /** Long enough to meet most of what an app does by itself every few minutes. */
    private fun leaveAlone() {
        step("Nothing happens for a long while")
        window(WindowKind.IDLE) { repeat(QUIET_STEPS) { settle() } }
    }

    private fun window(kind: WindowKind, block: () -> Unit) {
        recorder.record(WindowOpened(kind, busyCoroutines().size))
        block()
        recorder.record(WindowClosed(kind))
    }

    /** For the two-thread scenarios: releases the held response, answers whatever it leads to, then calls [onceHandled]. */
    private fun deliverHeldResponse(onceHandled: (finished: Boolean) -> Unit) {
        val late = held
        held = emptyList()
        late.forEach { backend.release(it) }
        settle()
        answerEverythingExceptHeld()
        onceHandled(backend.handlersFinished(late) && unfinishedWork().isEmpty())
        settle()
        checkpoint()
    }

    /** Answers follow-up requests too, whichever session's token they carry. A polling app would ask forever. */
    private fun answerEverythingExceptHeld() = answerRepeatedly { backend.unreleased() - held.toSet() }

    private fun answerRepeatedly(unanswered: () -> List<Int>) {
        repeat(MAX_FOLLOW_UPS) {
            val waiting = unanswered()
            if (waiting.isEmpty()) return
            waiting.forEach { backend.release(it) }
            settle()
        }
    }

    private fun switchDuringResponseWrite() {
        val firstHeld = held.minOrNull() ?: Int.MAX_VALUE
        val switch = SessionSwitch()

        step("The held response arrives; the session switches just before it is written")
        state.beforeWrite = { text ->
            // The held response may lead to another request, and only the last answer may be written.
            if (backend.markersSince(firstHeld, FIRST).any { it in text }) {
                state.beforeWrite = null
                recorder.record(SwitchAttempted(switch.overtakeCaller()))
            }
        }
        deliverHeldResponse { switch.join() }
        if (state.beforeWrite != null) {
            state.beforeWrite = null
            recorder.record(SwitchAttempted(SwitchOutcome.NOT_REACHED))
        }
        complete(switch)
    }

    private fun respondDuringSignOut(point: PausePoint) {
        val switch = SessionSwitch()
        val pause = SignOutPause(point, responding = Thread.currentThread(), signingOut = switch.thread)
        val stopAtClearing = { text: String -> if (recorder.markersIn(text).isEmpty()) pause.stopOnce() }

        step("The user signs out; the held response arrives in the middle of it")
        when (point) {
            PausePoint.BEFORE_WRITE -> state.beforeWrite = stopAtClearing
            PausePoint.AFTER_WRITE -> state.afterWrite = stopAtClearing
        }
        switch.start()
        waitFor { pause.reached || !switch.thread.isAlive }
        deliverHeldResponse { finished ->
            pause.end(if (finished) ResumeReason.RESPONSE_SETTLED else ResumeReason.UNRESOLVED)
            switch.join()
        }
        state.beforeWrite = null
        state.afterWrite = null
        complete(switch)
    }

    /** Does on this thread whatever part of the session switch the second thread could not do. */
    private fun complete(switch: SessionSwitch) {
        switch.join()
        if (!switch.called) signOut() else if (!switch.ended) finishSignOut()
        if (!switch.nextStarted) openSession(nextUser)
    }

    private fun checkpoint() {
        val exposed = subject.exposedState()
        val shown = look(exposed)
        recorder.record(
            Checkpoint(
                shown.text, recorder.markersIn(shown.text), matchesTrace = exposed == state.value, shown.waiting, shown.error,
                busyCoroutines().size,
            ),
        )
    }

    private fun checkWork() = recorder.record(WorkChecked(unfinishedWork().size))

    private fun settle() {
        repeat(MAX_FOLLOW_UPS) {
            scheduler.advanceTimeBy(settleBudget)
            scheduler.runCurrent()
            if (!waitForRealThreads()) return
        }
    }

    /**
     * Virtual time does not cover work on a real dispatcher such as Dispatchers.IO, so that work gets real time.
     *
     * @return true if some of it handed over a result, because that can lead to new work in virtual time.
     */
    private fun waitForRealThreads(): Boolean {
        val before = dispatcher.handedOver
        if (busyCoroutines().isEmpty()) return false
        val limit = if (onRealThreads().isEmpty() && before == 0) FIRST_HAND_OVER_LIMIT else HAND_OVER_LIMIT
        if (onRealThreads().isNotEmpty()) {
            waitFor(REAL_WORK_LIMIT) {
                scheduler.runCurrent()
                onRealThreads().isEmpty()
            }
            notWaitedFor += onRealThreads()
        }
        // Work that has just ended on a real thread hands over its result a moment later.
        waitFor(limit) { busyCoroutines().isEmpty() || dispatcher.handedOver > before }
        scheduler.runCurrent()
        return dispatcher.handedOver > before
    }

    private fun onRealThreads(): Set<Job> = (busyCoroutines() - notWaitedFor).let { it - it.onTestDispatcher() }

    private fun runningCoroutines(): Set<Job> {
        fun Job.descendants(): Sequence<Job> = children.flatMap { sequenceOf(it) + it.descendants() }
        // A bare Job or SupervisorJob is a container, not work.
        return roots.flatMap { it.descendants() }.filter { it is CoroutineScope && !it.isCompleted }.toSet()
    }

    private fun unfinishedWork(): Set<Job> = runningCoroutines().filterNot { it.belongsToCollector() }.toSet()

    /**
     * A long-lived coroutine, or what it runs for itself, such as the inner flow of `flatMapLatest`. After [settle] such a
     * one on the test dispatcher only waits for the next event. On any other dispatcher it may still be at work.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun Job.belongsToCollector(): Boolean =
        interceptor() in virtualDispatchers && generateSequence(this) { it.parent }.any { it in longLived }

    /** The same without those that cannot go on before the backend answers. */
    private fun busyCoroutines(): Set<Job> = unfinishedWork() - backend.waitingCoroutines()

    /** Work on any other dispatcher runs in real time. */
    private fun Set<Job>.onTestDispatcher(): Set<Job> = filter { it.interceptor() in virtualDispatchers }.toSet()

    private val virtualDispatchers: Set<ContinuationInterceptor> get() =
        setOf(dispatcher, backgroundDispatcher, Dispatchers.Main, Dispatchers.Main.immediate)

    /** Null for a coroutine that another thread is just creating: it is listed before it has a context. */
    private fun Job.interceptor(): ContinuationInterceptor? = try {
        (this as CoroutineScope).coroutineContext[ContinuationInterceptor]
    } catch (_: NullPointerException) {
        null
    }

    private fun step(description: String) = recorder.record(Step(description))

    private fun recordFailure(failure: Throwable) {
        // An app that does not catch network errors has a problem, but only two scenarios are about that.
        if (failure is SyntheticFailure && scenario != Scenario.OLD_REQUEST_FAILS && scenario != Scenario.SINGLE_SESSION) return
        recorder.record(AppFailure("${failure::class.simpleName}: ${failure.message}"))
    }

    private val nextUser: String = when (scenario) {
        Scenario.SAME_USER_AFTER_LOAD, Scenario.SAME_USER_BEFORE_LOAD -> FIRST_USER
        else -> OTHER_USER
    }

    /** Signs out, and in again if sign-out took effect, on a second thread. */
    private inner class SessionSwitch {
        @Volatile
        var called = false
            private set

        @Volatile
        var ended = false
            private set

        @Volatile
        var nextStarted = false
            private set

        val thread = Thread(::perform, "session-switch").apply { isDaemon = true }

        fun start() = thread.start()

        /** Called on the thread that is about to write the late response. */
        fun overtakeCaller(): SwitchOutcome {
            val caller = Thread.currentThread()
            start()
            var blocked = false
            waitFor {
                blocked = thread.waitsForLockOwnedBy(caller)
                blocked || !thread.isAlive
            }
            return when {
                blocked -> SwitchOutcome.EXCLUDED_BY_LOCK
                nextStarted -> SwitchOutcome.OVERTOOK
                called && !ended && !thread.isAlive -> SwitchOutcome.SIGN_OUT_NOT_SYNCHRONOUS
                else -> SwitchOutcome.UNRESOLVED
            }
        }

        fun join() {
            thread.join(REAL_TIME_LIMIT.inWholeMilliseconds)
            check(!thread.isAlive) { "Sign-out or sign-in did not return" }
        }

        private fun perform() {
            try {
                called = true
                recorder.record(SignOutStarted(FIRST))
                subject.signOut()
                ended = recorder.atomically {
                    // Under the recorder's lock, so no write can slip in between the look and the boundary.
                    val cleared = recorder.markersIn(look(state.value).text).isEmpty()
                    if (cleared) recorder.record(SessionEnded(FIRST))
                    cleared
                }
                if (!ended) return
                startSession(NEXT, nextUser)
                nextStarted = true
            } catch (failure: Throwable) { // An Error as well: it would end this thread, and nobody would know.
                recordFailure(failure)
            }
        }
    }

    /** Stops sign-out where it clears the state until the app has dealt with the late response, or is waiting for sign-out. */
    private inner class SignOutPause(
        private val point: PausePoint,
        private val responding: Thread,
        private val signingOut: Thread,
    ) {
        @Volatile
        var reached = false
            private set

        @Volatile
        private var ended: ResumeReason? = null

        fun end(reason: ResumeReason) {
            ended = reason
        }

        fun stopOnce() {
            if (reached || Thread.currentThread() !== signingOut) return
            recorder.record(SignOutPaused(point))
            reached = true
            var blocked = false
            waitFor {
                blocked = responding.waitsForLockOwnedBy(signingOut)
                blocked || ended != null
            }
            val waiting = if (blocked) ResumeReason.RESPONSE_WAITS_FOR_LOCK else ResumeReason.UNRESOLVED
            recorder.record(SignOutResumed(ended ?: waiting))
        }
    }

    private companion object {
        const val FIRST = 1
        const val NEXT = 2
        const val FIRST_USER = "user-a"
        const val OTHER_USER = "user-b"
        const val MAX_FOLLOW_UPS = 20
        const val QUIET_STEPS = 10
        val REAL_WORK_LIMIT = 1.seconds
        val HAND_OVER_LIMIT = 100.milliseconds

        /** For an app that has not used a real thread so far. Most never do, and only wait for a timer of their own. */
        val FIRST_HAND_OVER_LIMIT = 5.milliseconds
    }
}
