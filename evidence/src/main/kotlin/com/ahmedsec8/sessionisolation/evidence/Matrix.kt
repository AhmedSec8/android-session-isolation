package com.ahmedsec8.sessionisolation.evidence

import com.ahmedsec8.sessiondemo.GenerationGuardedSessionStore
import com.ahmedsec8.sessiondemo.StaleAcceptingSessionStore
import com.ahmedsec8.sessionisolation.DeliveryMode
import com.ahmedsec8.sessionisolation.DeliveryMode.HONOURS_CANCELLATION
import com.ahmedsec8.sessionisolation.DeliveryMode.SURVIVES_CANCELLATION
import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.SessionIsolationCheck
import com.ahmedsec8.sessionisolation.Trace
import com.ahmedsec8.sessionisolation.Verdict
import com.ahmedsec8.sessionisolation.Verdict.FAIL
import com.ahmedsec8.sessionisolation.Verdict.INCONCLUSIVE
import com.ahmedsec8.sessionisolation.Verdict.PASS
import com.ahmedsec8.sessionisolation.report.CheckResult
import com.ahmedsec8.sessionisolation.report.SubjectInfo
import com.ahmedsec8.sessionisolation.report.SubjectRole

/** One store and the verdict predicted for it in each scenario, in the order [Scenario] declares them. */
class MatrixRow(
    val subject: SubjectInfo,
    val construct: StoreConstructor,
    val delivery: DeliveryMode,
    predictions: List<Verdict>,
) {
    val predictions: Map<Scenario, Verdict> = Scenario.entries.zip(predictions).toMap()

    init {
        require(predictions.size == Scenario.entries.size)
    }

    fun trace(run: ScenarioAttempt): Trace =
        SessionIsolationCheck(factory = StoreSubject.factory(construct)).run(run.scenario, delivery, run.attempt)

    /** The prediction is made for the case, so it holds for every ordering of it. */
    fun check(run: ScenarioAttempt): CheckResult = CheckResult.of(subject, predictions.getValue(run.scenario), trace(run))

    override fun toString(): String = "${subject.name}, ${delivery.title}"
}

data class ScenarioAttempt(val scenario: Scenario, val attempt: Int) {
    override fun toString(): String = if (scenario.attempts == 1) "$scenario" else "$scenario #$attempt"

    companion object {
        val all: List<ScenarioAttempt> = Scenario.entries.flatMap { scenario -> (1..scenario.attempts).map { ScenarioAttempt(scenario, it) } }
    }
}

/** Predictions follow from each store's design. They are inputs to the report, never derived from a run. */
val MATRIX: List<MatrixRow> = listOf(
    row(
        "StaleAcceptingSessionStore", SubjectRole.BEFORE_FIX,
        "Writes every response it receives.",
        ::StaleAcceptingSessionStore,
        FAIL, FAIL, FAIL, FAIL, FAIL, FAIL, PASS, FAIL,
        FAIL, FAIL, FAIL, PASS, PASS, PASS,
    ),
    row(
        "GenerationGuardedSessionStore", SubjectRole.AFTER_FIX,
        "Clears state on sign-out and compares the session generation inside the write.",
        ::GenerationGuardedSessionStore,
        PASS, PASS, PASS, PASS, PASS, PASS, PASS, PASS,
        PASS, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "LockGuardedStore", "Correct: one lock covers the check and the write.",
        ::LockGuardedStore,
        PASS, PASS, PASS, PASS, PASS, PASS, PASS, PASS,
        PASS, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "LockGuardedStore, two requests", "Correct: the same store when each refresh needs two answers.",
        twoRequests(::LockGuardedStore),
        PASS, PASS, PASS, PASS, PASS, PASS, PASS, PASS,
        PASS, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "UserIdGuardedStore", "Compares the user instead of the session.",
        ::UserIdGuardedStore,
        PASS, PASS, PASS, FAIL, FAIL, PASS, PASS, PASS,
        PASS, PASS, FAIL, PASS, PASS, PASS,
    ),
    control(
        "LatestRequestWinsStore", "Drops a response only if a newer request was made.",
        ::LatestRequestWinsStore,
        PASS, FAIL, FAIL, PASS, FAIL, FAIL, PASS, FAIL,
        PASS, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "LatestRequestOfUserWinsStore", "Combines the two checks above.",
        ::LatestRequestOfUserWinsStore,
        PASS, PASS, PASS, PASS, FAIL, PASS, PASS, PASS,
        PASS, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "CheckThenWriteStore", "Checks the session, then writes as a separate step.",
        ::CheckThenWriteStore,
        PASS, PASS, PASS, PASS, PASS, FAIL, PASS, PASS,
        PASS, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "SuspendsAfterCheckStore", "Checks the session, then waits a moment before it writes.",
        ::SuspendsAfterCheckStore,
        PASS, PASS, PASS, PASS, PASS, FAIL, PASS, PASS,
        PASS, PASS, PASS, PASS, PASS, FAIL,
    ),
    control(
        "CheckOutsideLockStore", "Locks the write, but checks the session before taking the lock.",
        ::CheckOutsideLockStore,
        PASS, PASS, PASS, PASS, PASS, PASS, FAIL, PASS,
        PASS, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "SeparateGenerationStore", "Advances its session counter only after clearing the state.",
        ::SeparateGenerationStore,
        PASS, PASS, PASS, PASS, PASS, PASS, PASS, FAIL,
        PASS, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "SeparateGenerationStore, two requests", "The same defect when each refresh needs two answers.",
        twoRequests(::SeparateGenerationStore),
        PASS, PASS, PASS, PASS, PASS, PASS, PASS, FAIL,
        PASS, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "TwoStepSignOutStore", "The same defect when sign-out hides the name first and clears the rest later.",
        ::TwoStepSignOutStore,
        PASS, PASS, PASS, PASS, PASS, PASS, PASS, FAIL,
        PASS, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "UnguardedCacheStore", "Guards the state, but not the cache that the next refresh shows first.",
        ::UnguardedCacheStore,
        FAIL, FAIL, FAIL, FAIL, FAIL, PASS, FAIL, FAIL,
        PASS, PASS, FAIL, PASS, PASS, PASS,
    ),
    control(
        "CacheShownAtSignInStore", "Guards the state, but not the cache that the next sign-in shows first.",
        ::CacheShownAtSignInStore,
        PASS, PASS, FAIL, PASS, PASS, PASS, FAIL, FAIL,
        PASS, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "AnyAnswerWhileWaitingStore", "Takes any answer while the current session is waiting for one.",
        ::AnyAnswerWhileWaitingStore,
        PASS, PASS, PASS, PASS, PASS, PASS, PASS, PASS,
        FAIL, PASS, PASS, PASS, PASS, PASS,
    ),
    control(
        "UnguardedErrorStore", "Guards data, but shows any error.",
        ::UnguardedErrorStore,
        PASS, PASS, PASS, PASS, PASS, PASS, PASS, PASS,
        PASS, FAIL, PASS, PASS, PASS, PASS,
    ),
    control(
        "FirstAnswerOnlyStore", "Isolates sessions, but drops valid updates.",
        ::FirstAnswerOnlyStore,
        PASS, PASS, PASS, PASS, PASS, INCONCLUSIVE, PASS, PASS,
        PASS, PASS, PASS, FAIL, FAIL, PASS,
    ),
    control(
        "SwallowsErrorsStore", "Isolates sessions, but never reports a current error and waits forever.",
        ::SwallowsErrorsStore,
        PASS, PASS, PASS, PASS, PASS, PASS, PASS, PASS,
        PASS, PASS, PASS, PASS, FAIL, PASS,
    ),
    control(
        "CommitThenRevertStore", "Shows the old data, then removes it immediately.",
        ::CommitThenRevertStore,
        FAIL, FAIL, FAIL, FAIL, FAIL, FAIL, PASS, PASS,
        FAIL, FAIL, FAIL, PASS, PASS, PASS,
    ),
    control(
        "KeepsDataAfterSignOutStore", "Blocks late responses but does not clear state on sign-out.",
        ::KeepsDataAfterSignOutStore,
        FAIL, FAIL, FAIL, FAIL, FAIL, FAIL, FAIL, FAIL,
        FAIL, FAIL, FAIL, FAIL, PASS, FAIL,
    ),
    control(
        "CancelOnlyStore", "Only cancels the request on sign-out.",
        ::CancelOnlyStore,
        FAIL, FAIL, FAIL, FAIL, FAIL, FAIL, PASS, FAIL,
        FAIL, FAIL, FAIL, PASS, PASS, PASS,
    ),
    control(
        "CancelOnlyStore", "Only cancels the request on sign-out.",
        ::CancelOnlyStore,
        // It cancels before it clears, so nothing can arrive any more. Only an answer that is already being written gets through.
        PASS, PASS, PASS, PASS, PASS, FAIL, PASS, PASS,
        PASS, PASS, PASS, PASS, PASS, PASS,
        delivery = HONOURS_CANCELLATION,
    ),
    control(
        "UnrecordedStore", "Has the CommitThenRevert defect, but publishes where the recorder cannot see.",
        ::UnrecordedStore,
        INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE,
        INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE,
    ),
    control(
        "DetachedScopeStore", "Correct, but runs outside the observed scope.",
        ::DetachedScopeStore,
        INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE,
        INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE, INCONCLUSIVE,
    ),
)

private fun control(
    name: String,
    summary: String,
    construct: StoreConstructor,
    vararg predictions: Verdict,
    delivery: DeliveryMode = SURVIVES_CANCELLATION,
) = MatrixRow(SubjectInfo(name, SubjectRole.CONTROL, summary), construct, delivery, predictions.toList())

private fun row(
    name: String,
    role: SubjectRole,
    summary: String,
    construct: StoreConstructor,
    vararg predictions: Verdict,
) = MatrixRow(SubjectInfo(name, role, summary), construct, SURVIVES_CANCELLATION, predictions.toList())
