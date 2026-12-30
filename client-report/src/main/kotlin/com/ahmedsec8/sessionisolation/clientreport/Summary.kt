package com.ahmedsec8.sessionisolation.clientreport

import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.Verdict
import com.ahmedsec8.sessionisolation.ViolationKind

/** The cases every report has to mention, started or not. */
val PLANNED_CASES: List<String> = (1..8).map { "A0$it" }
val PLANNED_SCREEN_CASES: List<String> = listOf("A01", "A03", "A04")

/**
 * What the record says about one layer of the build under test. Repeated attempts are one case, and the worst counts.
 *
 * Only the planned cases are counted. A failure in any other check of the same build still decides the verdict: a leak
 * does not matter less because nobody had planned to find it there.
 */
class LayerSummary(record: RunRecord, val layer: Layer) {
    val planned: List<String> = if (layer == Layer.STATE) PLANNED_CASES else PLANNED_SCREEN_CASES
    private val main: List<Observation>
    private val further: List<Observation>

    init {
        val own = record.observations.filter { it.layer == layer && it.role != Role.COMPARISON }
        val (main, further) = own.partition { it.role == Role.PRODUCT && it.adapter == record.mainAdapter }
        this.main = main
        this.further = further
    }

    val verdicts: Map<String, Verdict> = planned.associateWith { id ->
        main.filter { it.caseId == id }.map { it.verdict }.maxByOrNull(::severity) ?: Verdict.NOT_RUN
    }
    val passed: Int get() = verdicts.values.count { it == Verdict.PASS }
    val notRun: Int get() = verdicts.values.count { it == Verdict.NOT_RUN }
    val furtherChecks: Int get() = further.size
    val furtherPassed: Int get() = further.count { it.verdict == Verdict.PASS }

    /** Whether evidence is missing anywhere, in the planned cases or in the others. */
    val hasGaps: Boolean get() = (main + further).any { it.verdict == Verdict.INCONCLUSIVE }

    /** The failure to talk about first: the gravest, and a planned case before any other. */
    val worstFailure: Observation? =
        (main + further).filter { it.verdict == Verdict.FAIL }.minByOrNull { ViolationKind.valueOf(it.reasonCode) }

    /** Some cases passed and others never started. That is not a run that did not happen, and not a pass. */
    private val partlyRun: Boolean get() = verdicts.values.toSet() == setOf(Verdict.PASS, Verdict.NOT_RUN)

    val verdict: Verdict
        get() = when {
            worstFailure != null -> Verdict.FAIL
            partlyRun -> Verdict.INCONCLUSIVE
            else -> verdicts.values.maxBy(::severity)
        }

    /** Which sentence answers the question of the report: what happened, not only that something did. */
    val answer: String
        get() = when (verdict) {
            Verdict.FAIL -> worstFailure?.reasonCode?.takeIf { it in FROM_ENDED_SESSIONS } ?: "FAIL_FUNCTION"
            Verdict.INCONCLUSIVE -> if (partlyRun) "PARTLY_RUN" else verdict.name
            Verdict.PASS, Verdict.NOT_RUN -> verdict.name
        }

    companion object {
        /** Failures in which an ended session still had an effect. */
        val FROM_ENDED_SESSIONS: Set<String> = setOf(
            ViolationKind.OTHER_USERS_DATA, ViolationKind.DATA_AFTER_SIGN_OUT, ViolationKind.OWN_OLDER_DATA, ViolationKind.OLD_ERROR,
            ViolationKind.STATE_DISTURBED,
        ).map { it.name }.toSet()

        private fun severity(verdict: Verdict): Int = when (verdict) {
            Verdict.PASS -> 0
            Verdict.NOT_RUN -> 1
            Verdict.INCONCLUSIVE -> 2
            Verdict.FAIL -> 3
        }
    }
}

/** A case with two orderings is not half a case: every attempt of a planned case that ran has to be there. */
internal fun RunRecord.requireCompleteCases() {
    val attempts = Scenario.entries.mapNotNull { scenario -> scenario.planCase?.let { it to scenario.attempts } }.toMap()
    val state = observations.filter { it.role == Role.PRODUCT && it.layer == Layer.STATE && it.adapter == mainAdapter }
    for ((caseId, results) in state.groupBy { it.caseId }) {
        val expected = (1..attempts.getOrDefault(caseId, 1)).map { "$caseId-$it" }
        val absent = expected - results.map { it.attemptId }.toSet()
        require(absent.isEmpty() || results.all { it.verdict == Verdict.NOT_RUN }) { "The record has no result for ${absent.joinToString()}" }
    }
}

enum class Priority { HIGH, MEDIUM, LOW, NONE }

/** Decided by what was proven, not by how it looks. */
fun priorityOf(reasonCode: String): Priority = when (reasonCode) {
    ViolationKind.OTHER_USERS_DATA.name, ViolationKind.DATA_AFTER_SIGN_OUT.name -> Priority.HIGH
    ViolationKind.OWN_OLDER_DATA.name, ViolationKind.OLD_ERROR.name, ViolationKind.CURRENT_DATA_REJECTED.name, ViolationKind.STATE_DISTURBED.name -> Priority.MEDIUM
    ViolationKind.ERROR_NOT_SHOWN.name, ViolationKind.ERROR_NOT_CLEARED.name, ViolationKind.WRONG_LOADING_STATE.name -> Priority.LOW
    else -> Priority.NONE
}

const val REASON_OK = "OK"

/** A pass as well: the app cancelled the old request, so there was no answer that could have reached it. */
const val REASON_CANCELLED = "REQUEST_CANCELLED"
const val REASON_NO_DEVICE = "NO_DEVICE"
const val REASON_NO_CODE = "NO_CODE"
const val REASON_NOT_READ = "NOT_READ"
const val REASON_FILE_MISSING = "EVIDENCE_FILE_MISSING"
