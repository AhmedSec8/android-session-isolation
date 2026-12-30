package com.ahmedsec8.sessionisolation

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Everything one scenario run observed, in the order it happened.
 *
 * A trace carries no implementation name. [Judge] receives only this object, so it cannot favour a subject.
 */
@Serializable
public data class Trace(
    val scenario: Scenario,
    val delivery: DeliveryMode,
    val entries: List<TraceEntry>,
    val attempt: Int = 1,
)

@Serializable
public data class TraceEntry(val seq: Int, val event: TraceEvent)

@Serializable
public sealed interface TraceEvent {
    /** The driver begins an action. Narrative only; the judge ignores it. */
    @Serializable
    @SerialName("step")
    public data class Step(val description: String) : TraceEvent

    @Serializable
    @SerialName("session-started")
    public data class SessionStarted(val generation: Int, val user: String) : TraceEvent

    /** The driver is about to call sign-out. Until [SessionEnded], the old session's data is still tolerated. */
    @Serializable
    @SerialName("sign-out-started")
    public data class SignOutStarted(val generation: Int) : TraceEvent

    /** From here on, nothing belonging to [generation] may be exposed. */
    @Serializable
    @SerialName("session-ended")
    public data class SessionEnded(val generation: Int) : TraceEvent

    /** The backend received a request. [generation] comes from the token presented, not from timing. */
    @Serializable
    @SerialName("request-received")
    public data class RequestReceived(val request: Int, val generation: Int, val marker: String) : TraceEvent

    /** The backend has decided the answer. [failureMarker] is set if the answer is an error. This does not prove arrival. */
    @Serializable
    @SerialName("response-released")
    public data class ResponseReleased(val request: Int, val failureMarker: String? = null) : TraceEvent

    /** Recorded on the app's own coroutine, immediately before the app code gets the payload or the error. */
    @Serializable
    @SerialName("response-delivered")
    public data class ResponseDelivered(val request: Int, val failureMarker: String? = null) : TraceEvent

    /**
     * The app stopped waiting before the response arrived. [cancelled] if it cancelled the request itself and its client
     * then drops the answer; otherwise the request had timed out.
     */
    @Serializable
    @SerialName("response-abandoned")
    public data class ResponseAbandoned(val request: Int, val cancelled: Boolean = false) : TraceEvent

    /** Whether the outermost app coroutine behind a request had ended when the run was over. */
    @Serializable
    @SerialName("handler-checked")
    public data class HandlerChecked(val request: Int, val finished: Boolean) : TraceEvent

    /**
     * How many coroutines in the test scope were still running. Those that were running before the first load
     * or were started by a sign-in are left out if they use the test dispatcher: an app may keep collectors alive.
     */
    @Serializable
    @SerialName("work-checked")
    public data class WorkChecked(val unfinished: Int) : TraceEvent

    /**
     * A write the state holder accepted. [changed] is false if the adapter renders the new value like the old one.
     * [markers] are the response markers and synthetic user names found in [text].
     * [waiting] and [error] are null if the adapter does not say whether the state shows loading or an error.
     */
    @Serializable
    @SerialName("state-committed")
    public data class StateCommitted(
        val text: String,
        val markers: List<String>,
        val changed: Boolean,
        val waiting: Boolean? = null,
        val error: Boolean? = null,
    ) : TraceEvent

    /** A compare-and-set the state holder refused because the state had moved on. */
    @Serializable
    @SerialName("commit-rejected")
    public data class CommitRejected(val text: String, val markers: List<String>) : TraceEvent

    /**
     * An independent read of what the app exposes. [matchesTrace] is false if the recorder missed a write.
     * [busy] is the number of coroutines that were still working. Those that wait for the backend do not count.
     */
    @Serializable
    @SerialName("checkpoint")
    public data class Checkpoint(
        val text: String,
        val markers: List<String>,
        val matchesTrace: Boolean,
        val waiting: Boolean? = null,
        val error: Boolean? = null,
        val busy: Int = 0,
    ) : TraceEvent

    /**
     * The app is left alone until the matching [WindowClosed], except for what [kind] says.
     * If it was still [busy] with something else, a change in the window may come from that.
     */
    @Serializable
    @SerialName("window-opened")
    public data class WindowOpened(val kind: WindowKind, val busy: Int = 0) : TraceEvent

    @Serializable
    @SerialName("window-closed")
    public data class WindowClosed(val kind: WindowKind) : TraceEvent

    /** Result of trying to switch sessions while the old response was about to be written. */
    @Serializable
    @SerialName("switch-attempted")
    public data class SwitchAttempted(val outcome: SwitchOutcome) : TraceEvent

    /** Sign-out, on its own thread, stopped immediately before or after the write that clears the state. */
    @Serializable
    @SerialName("sign-out-paused")
    public data class SignOutPaused(val point: PausePoint) : TraceEvent

    @Serializable
    @SerialName("sign-out-resumed")
    public data class SignOutResumed(val reason: ResumeReason) : TraceEvent

    @Serializable
    @SerialName("app-failure")
    public data class AppFailure(val description: String) : TraceEvent

    /** The end of the run. [writes] was counted by the state holder itself, not by the recorder. */
    @Serializable
    @SerialName("recording-closed")
    public data class RecordingClosed(val writes: Int) : TraceEvent
}

@Serializable
public enum class WindowKind {
    /** Time passes and nothing else happens. A change here has no known cause: a clock, a timer, or a late effect. */
    IDLE,

    /** Responses of ended sessions arrive, and no virtual time passes. A change here was caused by them. */
    OLD_RESPONSE,
}

@Serializable
public enum class SwitchOutcome {
    /** Sign-out and the next sign-in completed before the pending write landed. */
    OVERTOOK,

    /**
     * Sign-out was waiting for a lock owned by the writing thread, so this write cannot be overtaken.
     * It does not show that the app's check happened under the same lock; [Scenario.BEFORE_SIGN_OUT_WRITE] tests that.
     */
    EXCLUDED_BY_LOCK,

    /** Sign-out returned with the old session still in the state, so there was no session boundary to test against. */
    SIGN_OUT_NOT_SYNCHRONOUS,

    /** The switch neither completed nor was provably blocked by the writing thread. */
    UNRESOLVED,

    /** The held response never led to a write, so there was nothing to overtake. */
    NOT_REACHED,
}

@Serializable
public enum class PausePoint { BEFORE_WRITE, AFTER_WRITE }

@Serializable
public enum class ResumeReason {
    /** While sign-out was paused, every coroutine handling the response ran to its end. */
    RESPONSE_SETTLED,

    /** The app's response handling is waiting for a lock that the paused sign-out owns. */
    RESPONSE_WAITS_FOR_LOCK,

    /** Neither happened, so the response may still have been in progress. */
    UNRESOLVED,
}
