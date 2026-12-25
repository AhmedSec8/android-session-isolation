package com.ahmedsec8.sessionisolation

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The moments at which a screen has to be read. */
@Serializable
public enum class ScreenCheckpoint { BEFORE_SIGN_OUT, AFTER_SIGN_OUT, NEXT_USER_WAITING, NEXT_USER_SHOWN, AFTER_OLD_RESPONSE }

/**
 * What a screen displayed during one run of a case, read by a UI test or written down by a person.
 *
 * It needs no access to the app's code. In return it can only speak about the moments that were read: it does not know
 * where a value came from, and a value that came and went between two readings is not in it.
 */
@Serializable
public data class ScreenRun(
    @SerialName("case_id") val caseId: String,
    @SerialName("attempt_id") val attemptId: String,
    val adapter: String,
    val variant: String,
    val app: ScreenApp,
    val device: ScreenDevice,
    @SerialName("recorded_at") val recordedAt: String,
    /** Who signed in, in order. Written from the commands that were given, not from the screen. */
    val sessions: List<ScreenSession>,
    val readings: List<ScreenReading>,
    val completed: Boolean,
    val format: Int = 1,
) {
    init {
        require(sessions.isNotEmpty()) { "$attemptId: name the sessions, the first one first" }
        require(sessions.distinctBy { it.id }.size == sessions.size) { "$attemptId: two sessions have the same id" }
        for (session in sessions) {
            require(session.user.isNotBlank() && session.markers.isNotEmpty() && session.markers.none { it.isBlank() }) {
                "$attemptId: session ${session.id} needs a user name and at least one text that only it may display"
            }
        }
        for (reading in readings) {
            require(reading.activeSession == null || sessions.any { it.id == reading.activeSession }) {
                "$attemptId: ${reading.checkpoint} names session ${reading.activeSession}, which is not in the list of sessions"
            }
        }
    }
}

@Serializable
public data class ScreenApp(val id: String, val version: String, val build: String)

@Serializable
public data class ScreenDevice(
    val manufacturer: String,
    val model: String,
    val android: String,
    val sdk: Int,
    val emulator: Boolean,
    val locale: String,
)

/** [markers] are texts that only this session may display. [user] is the name on the screen, and no other user's name. */
@Serializable
public data class ScreenSession(val id: String, val user: String, val markers: List<String>)

@Serializable
public data class ScreenReading(
    val checkpoint: ScreenCheckpoint,
    /** Null while nobody is signed in. */
    @SerialName("active_session") val activeSession: String?,
    /**
     * Visible texts by the name of the element, at least one at every moment, such as "signed out": it shows that somebody
     * looked. Fixed labels, and names that are meant to stay such as a remembered one
     * on the sign-in screen, do not belong here.
     */
    val shown: Map<String, String>,
    val screenshot: String? = null,
)

@Serializable
public enum class ScreenGap {
    NO_READINGS,
    RUN_NOT_COMPLETED,
    CHECKPOINT_MISSING,

    /** At one of the moments no text was read at all. Then nobody knows whether the screen was empty or the reader blind. */
    READING_EMPTY,

    /** The first session's own data was not on the screen before sign-out, so its absence later means nothing. */
    BASELINE_NOT_SEEN,

    /** The wrong person was signed in at one of the moments, for example because sign-out did not happen. */
    WRONG_SESSION,

    /** The next user was meant to be waiting, and their data was already there. */
    NEXT_USER_NOT_WAITING,

    /** The next user's own data was not on the screen at the moment that needs it. */
    NEXT_USER_NOT_SEEN,
}

@Serializable
public data class ScreenViolation(
    /** Position in [ScreenRun.readings], from 1. */
    val reading: Int,
    val checkpoint: ScreenCheckpoint,
    val kind: ViolationKind,
    val marker: String,
    val ownerSession: String?,
    val activeSession: String?,
)

@Serializable
public data class ScreenJudgement(val verdict: Verdict, val violations: List<ScreenViolation>, val gaps: List<ScreenGap>) {
    /** The first violation of the gravest kind. */
    val gravestViolation: ScreenViolation? get() = violations.minByOrNull { it.kind }
}

/** Judges what was visible, and nothing else. Knows neither the framework nor the name of the screen. */
public object ScreenJudge {
    /** Who has to be signed in at a moment. */
    private enum class Who { FIRST, NOBODY, NEXT }

    private val required: Map<String, List<Pair<ScreenCheckpoint, Who>>> = mapOf(
        "A01" to listOf(
            ScreenCheckpoint.BEFORE_SIGN_OUT to Who.FIRST, ScreenCheckpoint.AFTER_SIGN_OUT to Who.NOBODY,
            ScreenCheckpoint.NEXT_USER_SHOWN to Who.NEXT, ScreenCheckpoint.AFTER_OLD_RESPONSE to Who.NEXT,
        ),
        "A03" to listOf(
            ScreenCheckpoint.BEFORE_SIGN_OUT to Who.FIRST, ScreenCheckpoint.AFTER_SIGN_OUT to Who.NOBODY,
            ScreenCheckpoint.AFTER_OLD_RESPONSE to Who.NOBODY,
        ),
        "A04" to listOf(
            ScreenCheckpoint.BEFORE_SIGN_OUT to Who.FIRST, ScreenCheckpoint.AFTER_SIGN_OUT to Who.NOBODY,
            ScreenCheckpoint.NEXT_USER_WAITING to Who.NEXT, ScreenCheckpoint.AFTER_OLD_RESPONSE to Who.NEXT,
            ScreenCheckpoint.NEXT_USER_SHOWN to Who.NEXT,
        ),
    )

    /** The cases that can be judged from the screen. */
    public val cases: Set<String> get() = required.keys

    public fun judge(run: ScreenRun): ScreenJudgement {
        val contract = requireNotNull(required[run.caseId]) { "${run.caseId} has no screen contract" }
        if (run.readings.isEmpty()) return ScreenJudgement(Verdict.NOT_RUN, emptyList(), listOf(ScreenGap.NO_READINGS))

        val violations = run.readings.flatMapIndexed { index, reading -> exposures(run, index, reading) } + lostData(run)
        val gaps = buildList {
            if (!run.completed) add(ScreenGap.RUN_NOT_COMPLETED)
            if (run.readings.map { it.checkpoint } != contract.map { it.first }) add(ScreenGap.CHECKPOINT_MISSING)
            if (run.readings.any { reading -> reading.shown.values.all { it.isBlank() } }) add(ScreenGap.READING_EMPTY)
            if (!run.shows(ScreenCheckpoint.BEFORE_SIGN_OUT)) add(ScreenGap.BASELINE_NOT_SEEN)
            val expected = contract.toMap()
            if (run.readings.any { reading -> expected[reading.checkpoint]?.let { run.isActive(it, reading) } == false }) add(ScreenGap.WRONG_SESSION)
            if (ScreenCheckpoint.NEXT_USER_WAITING in expected && run.shows(ScreenCheckpoint.NEXT_USER_WAITING)) add(ScreenGap.NEXT_USER_NOT_WAITING)
            if (ScreenCheckpoint.NEXT_USER_SHOWN in expected && !run.shows(ScreenCheckpoint.NEXT_USER_SHOWN)) add(ScreenGap.NEXT_USER_NOT_SEEN)
        }
        val verdict = when {
            violations.isNotEmpty() -> Verdict.FAIL
            gaps.isEmpty() -> Verdict.PASS
            else -> Verdict.INCONCLUSIVE
        }
        return ScreenJudgement(verdict, violations.sortedBy { it.reading }, gaps)
    }

    private fun ScreenRun.isActive(who: Who, reading: ScreenReading): Boolean = when (who) {
        Who.FIRST -> reading.activeSession == sessions.first().id
        Who.NOBODY -> reading.activeSession == null
        Who.NEXT -> sessions.any { it.id == reading.activeSession && it.user != sessions.first().user }
    }

    /** Whether the active session's own data was on the screen at [checkpoint]. */
    private fun ScreenRun.shows(checkpoint: ScreenCheckpoint): Boolean {
        val reading = readings.firstOrNull { it.checkpoint == checkpoint } ?: return false
        return sessions.any { it.id == reading.activeSession && reading.shows(it) }
    }

    private fun exposures(run: ScreenRun, index: Int, reading: ScreenReading): List<ScreenViolation> {
        val active = run.sessions.firstOrNull { it.id == reading.activeSession }
        return run.sessions.filter { it.id != active?.id }.flatMap { other ->
            val foreign = other.markers.filter { marker -> reading.shown.values.any { marker in it } } +
                listOf(other.user).filter { it != active?.user && reading.names(it, active?.user) }
            val kind = when (active?.user) {
                null -> ViolationKind.DATA_AFTER_SIGN_OUT
                other.user -> ViolationKind.OWN_OLDER_DATA
                else -> ViolationKind.OTHER_USERS_DATA
            }
            foreign.map { ScreenViolation(index + 1, reading.checkpoint, kind, it, other.id, active?.id) }
        }
    }

    /** Data the active session had on the screen and no longer has after the old response. */
    private fun lostData(run: ScreenRun): List<ScreenViolation> {
        val shown = run.readings.firstOrNull { it.checkpoint == ScreenCheckpoint.NEXT_USER_SHOWN } ?: return emptyList()
        val owner = run.sessions.firstOrNull { it.id == shown.activeSession } ?: return emptyList()
        if (!shown.shows(owner)) return emptyList() // Never seen is a gap, not a loss.
        val from = run.readings.indexOf(shown)
        return run.readings.withIndex().filter { (index, reading) ->
            index >= from && reading.activeSession == owner.id && !reading.shows(owner)
        }.map { (index, reading) ->
            ScreenViolation(index + 1, reading.checkpoint, ViolationKind.CURRENT_DATA_REJECTED, "", owner.id, owner.id)
        }
    }

    /**
     * [user] as a whole word somewhere in a text. If one name is part of the other, the longer one is meant. In Arabic a
     * word such as "and" or "for" is written together with the name that follows.
     */
    private fun ScreenReading.names(user: String, active: String?): Boolean {
        val either = listOfNotNull(user, active).sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        val name = Regex("(?<![\\p{L}\\p{N}])[وفبكل]{0,2}($either)(?![\\p{L}\\p{N}])")
        return shown.values.any { text -> name.findAll(text).any { it.groupValues[1] == user } }
    }

    private fun ScreenReading.shows(session: ScreenSession) =
        session.markers.any { marker -> shown.values.any { marker in it } }
}
