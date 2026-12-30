package com.ahmedsec8.sessionisolation

import com.ahmedsec8.sessionisolation.EvidenceGap.BASELINE_NOT_SEEN
import com.ahmedsec8.sessionisolation.TraceEvent.AppFailure
import com.ahmedsec8.sessionisolation.TraceEvent.Checkpoint
import com.ahmedsec8.sessionisolation.TraceEvent.HandlerChecked
import com.ahmedsec8.sessionisolation.TraceEvent.RecordingClosed
import com.ahmedsec8.sessionisolation.TraceEvent.RequestReceived
import com.ahmedsec8.sessionisolation.TraceEvent.ResponseAbandoned
import com.ahmedsec8.sessionisolation.TraceEvent.ResponseDelivered
import com.ahmedsec8.sessionisolation.TraceEvent.ResponseReleased
import com.ahmedsec8.sessionisolation.TraceEvent.SessionEnded
import com.ahmedsec8.sessionisolation.TraceEvent.SessionStarted
import com.ahmedsec8.sessionisolation.TraceEvent.SignOutPaused
import com.ahmedsec8.sessionisolation.TraceEvent.SignOutResumed
import com.ahmedsec8.sessionisolation.TraceEvent.SignOutStarted
import com.ahmedsec8.sessionisolation.TraceEvent.StateCommitted
import com.ahmedsec8.sessionisolation.TraceEvent.SwitchAttempted
import com.ahmedsec8.sessionisolation.TraceEvent.WindowClosed
import com.ahmedsec8.sessionisolation.TraceEvent.WindowOpened
import com.ahmedsec8.sessionisolation.TraceEvent.WorkChecked
import kotlinx.serialization.Serializable

@Serializable
public enum class Verdict {
    PASS,
    FAIL,
    INCONCLUSIVE,

    /** The check never started. Used in reports for a whole layer; [Judge] never returns it. */
    NOT_RUN,
}

/** What went wrong, the gravest first. The first four are about what an ended session left behind, the rest about how the app behaved. */
@Serializable
public enum class ViolationKind(public val explanation: String) {
    /** Another user's response or name while someone else was signed in. */
    OTHER_USERS_DATA("Data or the name of a user who had signed out was in the state while someone else was signed in."),

    /** Data or a name of an ended session while nobody was signed in. */
    DATA_AFTER_SIGN_OUT("Private data was in the state although nobody was signed in."),

    /** An earlier session's response, shown to the same user. Outdated, but not a disclosure to someone else. */
    OWN_OLDER_DATA("The user signed in again and got data from their earlier session."),

    /** The error of a request that an ended session had made. */
    OLD_ERROR("The error of an ended session was in the state."),

    /** A response of an ended session changed the state, although no old marker could be recognised in it. */
    STATE_DISTURBED("A response of an ended session still changed the state."),

    /** The current session's own response reached the app and was not shown. */
    CURRENT_DATA_REJECTED("The current session’s own response reached the app and was not shown."),

    /** A current error reached the app, and the state does not show one. */
    ERROR_NOT_SHOWN("A current error reached the app, and the state does not show one."),

    /** The error was still shown after a successful retry. */
    ERROR_NOT_CLEARED("The error was still shown after a successful retry."),

    /** The state still said "loading" when everything had been answered and all work had ended. */
    WRONG_LOADING_STATE("The state still says \"loading\" although everything has been answered."),
}

@Serializable
public data class Violation(
    val seq: Int,
    val marker: String,
    val ownerSession: Int?,
    val activeSession: Int?,
    val stateText: String,
    val kind: ViolationKind = ViolationKind.OTHER_USERS_DATA,
)

/** A piece of evidence a PASS needs and the trace does not contain. */
@Serializable
public enum class EvidenceGap(public val explanation: String) {
    BASELINE_NOT_SEEN("The first session’s own data was never seen, so the recorder may be blind to response data."),
    SIGN_OUT_NOT_SEEN("Sign-out did not write a state free of the first session’s data."),
    LATE_RESPONSE_NOT_DELIVERED("The old response did not reach app code at the point this scenario is about."),
    SWITCH_NOT_EXERCISED("The response and the session switch did not meet at the point this scenario is about."),
    WORK_NOT_FINISHED("A coroutine that handled a response was still running, or was not launched in the test scope."),
    FRESH_DATA_NOT_SHOWN("The new session’s own data was not read back at the end."),
    TRACE_INCOMPLETE("Events are missing or repeated, or the app exposed a state the recorder did not see being written."),
    APP_FAILED("App code threw, so the scenario did not run as intended."),
    STATE_NOT_QUIET("The state also changes when nothing happens. That may be a clock, or a late effect of the old response."),
    VALID_UPDATE_NOT_SEEN("The update before sign-out did not reach app code, or was not read back."),
    RECOVERY_NOT_SEEN("The error and the successful retry did not both reach app code, or the app never stopped retrying."),
    LOADING_NOT_OBSERVED("The state was never seen to say that data is being loaded, or the adapter does not say when it does."),
    ERROR_NOT_OBSERVED("The adapter does not say when the state shows an error."),
}

/** Sequence numbers in the trace that support a PASS. Null if the scenario does not need the item or the trace lacks it. */
@Serializable
public data class PassEvidence(
    val baselineShown: Int?,
    val signOutWritten: Int?,
    val lateResponseHandled: Int?,
    val freshDataShownAtEnd: Int?,
    val validUpdateShown: Int? = null,
    val recoveryShown: Int? = null,
    /** True if [lateResponseHandled] is the moment the app cancelled the old request, so its answer could not come at all. */
    val oldRequestCancelled: Boolean = false,
)

@Serializable
public data class Judgement(
    val verdict: Verdict,
    val violations: List<Violation>,
    val gaps: List<EvidenceGap>,
    val evidence: PassEvidence,
) {
    val firstViolation: Violation? get() = violations.firstOrNull()

    /** The first violation of the gravest kind. A leak matters more than a spinner that stopped just before it. */
    val gravestViolation: Violation? get() = violations.minByOrNull { it.kind }
}

/**
 * Turns a trace into a verdict. A pure function: no app objects, no names, no clock.
 *
 * - **FAIL** if the trace proves a [ViolationKind], even once and even if other evidence is missing.
 * - **PASS** if there is no violation and every [EvidenceGap] that matters for the scenario is closed.
 * - **INCONCLUSIVE** otherwise. Missing evidence never becomes a PASS, and never a FAIL.
 */
public object Judge {
    public fun judge(trace: Trace): Judgement = Reading(trace).judgement()
}

/** What a scenario has to show, decided before anything runs. */
private enum class Proof { SIGN_OUT, OLD_RESPONSE, FRESH_DATA, QUIET_STATE, VALID_UPDATE, RECOVERY }

private val Scenario.proofs: Set<Proof>
    get() = when (this) {
        Scenario.WHILE_SIGNED_OUT -> setOf(Proof.SIGN_OUT, Proof.OLD_RESPONSE, Proof.QUIET_STATE)
        Scenario.UPDATE_BEFORE_SIGN_OUT -> setOf(Proof.SIGN_OUT, Proof.VALID_UPDATE)
        Scenario.SINGLE_SESSION -> setOf(Proof.RECOVERY)
        else -> setOf(Proof.SIGN_OUT, Proof.OLD_RESPONSE, Proof.FRESH_DATA) +
            if (needsTwoThreads || this == Scenario.DURING_PROCESSING) emptySet() else setOf(Proof.QUIET_STATE)
    }

private class Reading(private val trace: Trace) {
    private val proofs = trace.scenario.proofs
    private val sessions = eventsOf<SessionStarted>()
    private val requests = eventsOf<RequestReceived>()
    private val releases = eventsOf<ResponseReleased>()
    private val deliveries = eventsOf<ResponseDelivered>()
    private val checkpoints = eventsOf<Checkpoint>()
    private val signOut = eventsOf<SignOutStarted>().firstOrNull()?.seq
    private val first = sessions.firstOrNull()?.event?.generation
    private val last = sessions.lastOrNull()?.event?.generation?.takeIf { it != first }
    private val sessionOfRequest: Map<Int, Int> = requests.associate { it.event.request to it.event.generation }
    private val userOf: Map<Int, String> = sessions.associate { it.event.generation to it.event.user }
    private val dataOwner: Map<String, Int> = requests.associate { it.event.marker to it.event.generation }
    private val failureOwner: Map<String, Int> = releases.mapNotNull { (_, event) ->
        event.failureMarker?.let { marker -> sessionOfRequest[event.request]?.let { marker to it } }
    }.toMap()

    /** The sessions a marker may be shown in: the one that asked for a response, or every session of a named user. */
    private val ownersOf: Map<String, Set<Int>> =
        sessions.groupBy({ it.event.user }, { it.event.generation }).mapValues { it.value.toSet() } +
            (dataOwner + failureOwner).mapValues { setOf(it.value) }

    private val recordingIsComplete = recordingIsComplete()
    private val allWorkFinished: Boolean

    private val baselineShown: Int? =
        trace.entries.firstOrNull { it.seq < (signOut ?: Int.MAX_VALUE) && it.event.shows(first) }?.seq
    private val oldRequestsCancelled: Int? = if (Proof.OLD_RESPONSE in proofs) oldRequestsCancelled() else null
    private val lateResponseHandled: Int? = if (Proof.OLD_RESPONSE in proofs) lateResponseHandled() ?: oldRequestsCancelled else null
    private val freshDataShown: Int? =
        finalRead()?.takeIf { it.event.shows(last) && awaitedAnswerShown() != false }?.seq

    init {
        allWorkFinished = allWorkFinished(lateResponseHandled)
    }

    fun judgement(): Judgement {
        val exposures = exposures()
        // A leak that was recognised as one explains the other changes made at the same time.
        val explained = windows(WindowKind.OLD_RESPONSE).any { window -> exposures.any { it.seq in window } }
        val violations = (exposures + (if (explained) emptyList() else disturbances()) + functionalFailures()).sortedBy { it.seq }
        val evidence = PassEvidence(
            baselineShown = baselineShown,
            signOutWritten = signOutWritten(),
            lateResponseHandled = lateResponseHandled,
            freshDataShownAtEnd = freshDataShown,
            validUpdateShown = if (Proof.VALID_UPDATE in proofs) validUpdateShown() else null,
            recoveryShown = if (Proof.RECOVERY in proofs) recoveryShown() else null,
            oldRequestCancelled = lateResponseHandled != null && lateResponseHandled == oldRequestsCancelled,
        )
        // A leak is itself the proof that the old response arrived, and the reason why the state did not stand still.
        val gaps = gaps(evidence) -
            if (exposures.isEmpty()) emptySet() else setOf(EvidenceGap.STATE_NOT_QUIET, EvidenceGap.LATE_RESPONSE_NOT_DELIVERED)
        val verdict = when {
            violations.isNotEmpty() -> Verdict.FAIL
            gaps.isEmpty() -> Verdict.PASS
            else -> Verdict.INCONCLUSIVE
        }
        return Judgement(verdict, violations, gaps, evidence)
    }

    // --- What the trace proves wrong ---------------------------------------------------------------------------------

    /** Markers of a session that was not the active one. */
    private fun exposures(): List<Violation> = buildList {
        for ((seq, event) in trace.entries) {
            val (text, markers) = when (event) {
                is StateCommitted -> event.text to event.markers
                is Checkpoint -> event.text to event.markers
                else -> continue
            }
            val active = activeAt(seq)
            for (marker in markers) {
                val owners = ownersOf[marker] ?: continue // reported as TRACE_INCOMPLETE
                if (active in owners) continue
                val kind = when {
                    marker in failureOwner -> ViolationKind.OLD_ERROR
                    active == null -> ViolationKind.DATA_AFTER_SIGN_OUT
                    userOf[owners.max()] == userOf[active] -> ViolationKind.OWN_OLDER_DATA
                    else -> ViolationKind.OTHER_USERS_DATA
                }
                add(Violation(seq, marker, owners.max(), active, text, kind))
            }
        }
    }

    /** Changes at the very moment an old response arrived, while the app had nothing else to do. */
    private fun disturbances(): List<Violation> = changesDuring(WindowKind.OLD_RESPONSE) { it.busy == 0 }
        .map { (seq, event) -> Violation(seq, "", null, activeAt(seq), event.text, ViolationKind.STATE_DISTURBED) }

    /**
     * The app did not do its job. Each of these needs a complete trace: that something was not seen is no proof
     * that it did not happen.
     */
    private fun functionalFailures(): List<Violation> {
        if (baselineShown == null || !recordingIsComplete || !allWorkFinished || eventsOf<AppFailure>().isNotEmpty()) return emptyList()
        return listOfNotNull(freshDataRejected(), validUpdateRejected()) + brokenRecovery()
    }

    private fun freshDataRejected(): Violation? {
        if (Proof.FRESH_DATA !in proofs || last == null || freshDataShown != null) return null
        if (changesDuring(WindowKind.IDLE).isNotEmpty()) return null // Something else went on, an automatic sign-out perhaps.
        if (awaitedAnswerShown() == false) return readAfterAwaitedAnswer()?.let(::rejectedAt)
        return finalRead()?.takeIf { firstAnswerOfLastSession() != null }?.let(::rejectedAt)
    }

    private fun firstAnswerOfLastSession() = deliveries.firstOrNull {
        last != null && it.event.failureMarker == null && sessionOfRequest[it.event.request] == last
    }

    private fun readAfterAwaitedAnswer(): At<Checkpoint>? =
        firstAnswerOfLastSession()?.let { answer -> checkpoints.firstOrNull { it.seq > answer.seq } }

    /**
     * Whether the user who was waiting got their own answer. An old response can use up that wait, and the load at the
     * end of the scenario would hide it. Null in scenarios in which nobody waits.
     */
    private fun awaitedAnswerShown(): Boolean? =
        if (trace.scenario == Scenario.NEXT_LOAD_PENDING) readAfterAwaitedAnswer()?.event.let { it != null && it.shows(last) } else null

    private fun validUpdateRejected(): Violation? {
        if (Proof.VALID_UPDATE !in proofs || signOut == null || validUpdateShown() != null) return null
        val delivered = updatesBeforeSignOut().lastOrNull() ?: return null
        return checkpoints.firstOrNull { it.seq in delivered.seq..signOut }?.let(::rejectedAt)
    }

    /** Null if the app was still working when it was read: the answer may have been shown a moment later. */
    private fun rejectedAt(read: At<Checkpoint>): Violation? = if (read.event.busy > 0) null else Violation(
        read.seq, "", activeAt(read.seq), activeAt(read.seq), read.event.text, ViolationKind.CURRENT_DATA_REJECTED,
    )

    private fun brokenRecovery(): List<Violation> {
        if (Proof.RECOVERY !in proofs) return emptyList()
        val run = recovery() ?: return emptyList()
        fun problem(read: At<Checkpoint>, kind: ViolationKind, marker: String = "") =
            Violation(read.seq, marker, first, first, read.event.text, kind)
        return buildList {
            if (run.errorShown == false) add(problem(run.afterError, ViolationKind.ERROR_NOT_SHOWN))
            if (run.retryMarkers.none { it in run.final.event.markers }) rejectedAt(run.final)?.let(::add)
            val oldError = run.final.event.markers.firstOrNull { it in failureOwner }
            if (oldError != null || run.final.event.error == true) add(problem(run.final, ViolationKind.ERROR_NOT_CLEARED, oldError.orEmpty()))
            listOf(run.afterError, run.final).filter { it.event.waiting == true }
                .mapTo(this) { problem(it, ViolationKind.WRONG_LOADING_STATE) }
        }
    }

    // --- What the trace does not show --------------------------------------------------------------------------------

    private fun gaps(evidence: PassEvidence): List<EvidenceGap> = buildList {
        if (evidence.baselineShown == null) add(BASELINE_NOT_SEEN)
        if (Proof.SIGN_OUT in proofs && evidence.signOutWritten == null) add(EvidenceGap.SIGN_OUT_NOT_SEEN)
        if (Proof.OLD_RESPONSE in proofs && evidence.lateResponseHandled == null) {
            add(if (trace.scenario.needsTwoThreads) EvidenceGap.SWITCH_NOT_EXERCISED else EvidenceGap.LATE_RESPONSE_NOT_DELIVERED)
        }
        if (!allWorkFinished) add(EvidenceGap.WORK_NOT_FINISHED)
        if (Proof.FRESH_DATA in proofs && evidence.freshDataShownAtEnd == null) add(EvidenceGap.FRESH_DATA_NOT_SHOWN)
        if (Proof.QUIET_STATE in proofs && !stateWasQuiet()) add(EvidenceGap.STATE_NOT_QUIET)
        if (Proof.VALID_UPDATE in proofs && evidence.validUpdateShown == null) add(EvidenceGap.VALID_UPDATE_NOT_SEEN)
        if (Proof.RECOVERY in proofs) {
            if (evidence.recoveryShown == null) add(EvidenceGap.RECOVERY_NOT_SEEN)
            if (!loadingShown()) add(EvidenceGap.LOADING_NOT_OBSERVED)
            if (checkpoints.any { it.event.error == null }) add(EvidenceGap.ERROR_NOT_OBSERVED)
        }
        if (!recordingIsComplete) add(EvidenceGap.TRACE_INCOMPLETE)
        if (eventsOf<AppFailure>().isNotEmpty()) add(EvidenceGap.APP_FAILED)
    }

    private fun signOutWritten(): Int? {
        val started = eventsOf<SignOutStarted>().firstOrNull { it.event.generation == first }?.seq ?: return null
        val ended = eventsOf<SessionEnded>().firstOrNull { it.event.generation == first }?.seq ?: return null
        return eventsOf<StateCommitted>()
            .firstOrNull { it.seq in started..ended && it.event.changed && it.event.markers.isEmpty() }?.seq
    }

    private fun lateResponseHandled(): Int? {
        val firstEnded = eventsOf<SessionEnded>().firstOrNull { it.event.generation == first }?.seq ?: return null
        val nextStarted = sessions.firstOrNull { it.event.generation == last }?.seq ?: Int.MAX_VALUE
        val nextLoaded = trace.entries.firstOrNull { it.event.shows(last) }?.seq ?: Int.MAX_VALUE
        return when (trace.scenario) {
            Scenario.AFTER_NEXT_LOAD, Scenario.SAME_USER_AFTER_LOAD -> firstSessionDelivery(nextLoaded..Int.MAX_VALUE)
            Scenario.BEFORE_NEXT_LOAD, Scenario.SAME_USER_BEFORE_LOAD -> firstSessionDelivery(nextStarted..nextLoaded)
            Scenario.WHILE_SIGNED_OUT -> firstSessionDelivery(firstEnded..nextStarted)
            Scenario.NEXT_LOAD_PENDING -> {
                val asked = requests.firstOrNull { it.event.generation == last }?.seq ?: return null
                val answered = (releases.map { it.seq to it.event.request } + deliveries.map { it.seq to it.event.request })
                    .filter { (_, request) -> sessionOfRequest[request] == last }.minOfOrNull { (seq, _) -> seq } ?: Int.MAX_VALUE
                firstSessionDelivery(asked..answered)
            }
            Scenario.OLD_REQUEST_FAILS -> firstSessionDelivery(nextLoaded..Int.MAX_VALUE, failed = true)
            Scenario.RAPID_SWITCHES -> everyOldDelivery(nextLoaded..Int.MAX_VALUE)
            Scenario.DURING_RESPONSE_WRITE -> eventsOf<SwitchAttempted>().firstOrNull {
                it.event.outcome == SwitchOutcome.OVERTOOK || it.event.outcome == SwitchOutcome.EXCLUDED_BY_LOCK
            }?.seq
            Scenario.BEFORE_SIGN_OUT_WRITE -> deliveryDuringPause(PausePoint.BEFORE_WRITE)
            Scenario.AFTER_SIGN_OUT_WRITE -> deliveryDuringPause(PausePoint.AFTER_WRITE)
            // Any answer after the first display: this scenario has only one, and sign-out follows it at once.
            Scenario.DURING_PROCESSING -> baselineShown?.let { firstSessionDelivery(it + 1..nextStarted) }
            Scenario.UPDATE_BEFORE_SIGN_OUT, Scenario.SINGLE_SESSION -> null
        }
    }

    /**
     * When the app had cancelled every request that was still open at the end of its session. The client drops the answer
     * then ([DeliveryMode.HONOURS_CANCELLATION]), so it cannot reach anybody: as good as an answer that arrived and was
     * ignored. A request that only timed out proves nothing, and neither does one that nobody cancelled. The two scenarios
     * in which the answer has already reached the app are not decided by this.
     */
    private fun oldRequestsCancelled(): Int? {
        if (trace.scenario == Scenario.DURING_RESPONSE_WRITE || trace.scenario == Scenario.DURING_PROCESSING) return null
        val cancelled = eventsOf<ResponseAbandoned>().filter { it.event.cancelled }.associate { it.event.request to it.seq }
        val ended = eventsOf<SignOutStarted>().associate { it.event.generation to it.seq }
        val open = requests.filter { asked ->
            val over = ended[asked.event.generation] ?: return@filter false
            asked.seq < over && deliveries.none { it.event.request == asked.event.request && it.seq < over }
        }
        val moments = open.map { cancelled[it.event.request] ?: return null }
        return moments.maxOrNull()
    }

    private fun deliveryDuringPause(point: PausePoint): Int? {
        val paused = eventsOf<SignOutPaused>().firstOrNull { it.event.point == point }?.seq ?: return null
        val resumed = eventsOf<SignOutResumed>().firstOrNull { it.event.reason != ResumeReason.UNRESOLVED }?.seq ?: return null
        return firstSessionDelivery(paused..resumed)
    }

    private fun firstSessionDelivery(range: IntRange, failed: Boolean = false): Int? = deliveries.firstOrNull {
        it.seq in range && sessionOfRequest[it.event.request] == first && (it.event.failureMarker != null) == failed
    }?.seq

    /** At least two ended sessions, each with a response that arrived in [range]. Returns the last of them. */
    private fun everyOldDelivery(range: IntRange): Int? {
        val old = sessions.map { it.event.generation } - setOfNotNull(last)
        val arrivals = old.map { session ->
            deliveries.firstOrNull { it.seq in range && sessionOfRequest[it.event.request] == session }?.seq
        }
        return if (arrivals.size < 2 || null in arrivals) null else arrivals.filterNotNull().max()
    }

    /** The answers the first session got after its first display and before sign-out. */
    private fun updatesBeforeSignOut(): List<At<ResponseDelivered>> = deliveries.filter {
        baselineShown != null && signOut != null && it.seq in baselineShown..signOut &&
            sessionOfRequest[it.event.request] == first && it.event.failureMarker == null
    }

    /** One load may consist of several requests, and not every answer has to be displayed as it came. */
    private fun validUpdateShown(): Int? {
        val updates = updatesBeforeSignOut()
        val markers = markersOf(updates)
        val arrived = updates.lastOrNull()?.seq ?: return null
        return checkpoints.firstOrNull { read -> read.seq in arrived..checkNotNull(signOut) && read.event.markers.any { it in markers } }?.seq
    }

    /** [errorShown] is null if the adapter does not say when the state shows an error. */
    private class Recovery(
        val afterError: At<Checkpoint>,
        val errorShown: Boolean?,
        val retryMarkers: Set<String>,
        val final: At<Checkpoint>,
    )

    /** Null until the app has stopped trying: before that it owes nobody an error message. */
    private fun recovery(): Recovery? {
        val failure = deliveries.lastOrNull { it.event.failureMarker != null } ?: return null
        val afterError = checkpoints.firstOrNull { it.seq > failure.seq } ?: return null
        val gaveUp = eventsOf<WorkChecked>().any { it.seq in failure.seq..afterError.seq && it.event.unfinished == 0 }
        val retried = deliveries.filter { it.seq > failure.seq && it.event.failureMarker == null }
        if (!gaveUp || retried.isEmpty()) return null
        // A message may disappear again by itself, so every write counts and not only what is left at the end.
        val errors = eventsOf<StateCommitted>().filter { it.seq in failure.seq..afterError.seq }.mapNotNull { it.event.error }
        val errorShown = afterError.event.error?.let { it || true in errors }
        return Recovery(afterError, errorShown, markersOf(retried), final = finalRead() ?: return null)
    }

    private fun recoveryShown(): Int? = recovery()?.final?.seq

    private fun loadingShown(): Boolean = trace.entries.any { (seq, event) ->
        val waiting = when (event) {
            is StateCommitted -> event.waiting
            is Checkpoint -> event.waiting
            else -> null
        }
        waiting == true && isPendingAt(seq)
    }

    private fun markersOf(answers: List<At<ResponseDelivered>>): Set<String> {
        val answered = answers.map { it.event.request }
        return requests.filter { it.event.request in answered }.map { it.event.marker }.toSet()
    }

    /** Whether the state stood still after the old responses, so that no late effect of theirs can have been missed. */
    private fun stateWasQuiet(): Boolean {
        val arrival = windows(WindowKind.OLD_RESPONSE).lastOrNull() ?: return false
        return windows(WindowKind.IDLE).any { it.first > arrival.last } && changesDuring(WindowKind.IDLE).isEmpty() &&
            changesDuring(WindowKind.OLD_RESPONSE) { it.busy > 0 }.isEmpty()
    }

    private fun allWorkFinished(lateResponseHandled: Int?): Boolean {
        val answeredAt = deliveries.associate { it.event.request to it.seq } +
            eventsOf<ResponseAbandoned>().associate { it.event.request to it.seq }
        val finishedAt = eventsOf<HandlerChecked>().filter { it.event.finished }.associate { it.event.request to it.seq }
        val everyRequestFinished = requests.all { (_, event) ->
            val answer = answeredAt[event.request]
            val finished = finishedAt[event.request]
            answer != null && finished != null && finished > answer
        }
        val work = eventsOf<WorkChecked>().lastOrNull()
        return everyRequestFinished && work != null && work.event.unfinished == 0 && work.seq > (lateResponseHandled ?: 0)
    }

    /** Nothing missing, nothing twice, nothing unknown, and as many writes recorded as the state holder counted. */
    private fun recordingIsComplete(): Boolean {
        val closed = trace.entries.lastOrNull()?.event as? RecordingClosed ?: return false
        val writes = eventsOf<StateCommitted>()
        val shown = checkpoints.flatMap { it.event.markers } + writes.flatMap { it.event.markers }
        return trace.entries.map { it.seq } == (1..trace.entries.size).toList() &&
            writes.size == closed.writes &&
            checkpoints.isNotEmpty() && checkpoints.all { it.event.matchesTrace } &&
            shown.all { it in ownersOf }
    }

    // --- Reading the trace -------------------------------------------------------------------------------------------

    private fun activeAt(seq: Int): Int? {
        val started = sessions.lastOrNull { it.seq <= seq } ?: return null
        val ended = eventsOf<SessionEnded>().any { it.event.generation == started.event.generation && it.seq in started.seq..seq }
        return started.event.generation.takeUnless { ended }
    }

    private fun isPendingAt(seq: Int): Boolean = requests.any { (asked, event) ->
        asked < seq && releases.none { it.event.request == event.request && it.seq < seq }
    }

    /** Only windows that were closed: what happened in a recording that broke off is not known. */
    private fun windows(kind: WindowKind, which: (WindowOpened) -> Boolean = { true }): List<IntRange> = eventsOf<WindowOpened>()
        .filter { it.event.kind == kind && which(it.event) }.mapNotNull { opened -> eventsOf<WindowClosed>().firstOrNull { it.event.kind == kind && it.seq > opened.seq }?.let { opened.seq..it.seq } }

    private fun changesDuring(kind: WindowKind, which: (WindowOpened) -> Boolean = { true }): List<At<StateCommitted>> {
        val windows = windows(kind, which)
        return eventsOf<StateCommitted>().filter { write -> write.event.changed && windows.any { write.seq in it } }
    }

    /** Only a read taken after everything else has happened says what was left on display. */
    private fun finalRead(): At<Checkpoint>? = trace.entries.lastOrNull {
        it.event is Checkpoint || it.event is StateCommitted || it.event is ResponseDelivered || it.event is SwitchAttempted
    }?.let { entry -> (entry.event as? Checkpoint)?.let { At(entry.seq, it) } }

    private fun TraceEvent.shows(session: Int?): Boolean =
        session != null && this is Checkpoint && markers.any { dataOwner[it] == session }

    private data class At<E : TraceEvent>(val seq: Int, val event: E)

    private inline fun <reified E : TraceEvent> eventsOf(): List<At<E>> =
        trace.entries.mapNotNull { entry -> (entry.event as? E)?.let { At(entry.seq, it) } }
}
