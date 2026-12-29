package com.ahmedsec8.sessionisolation

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs the scenarios on your state holder and fails the test if anything from an ended session can reach the next one, or
 * if the current session does not work as it should. This is the whole test most apps need:
 *
 * ```
 * @Test
 * fun inboxIsIsolated() = assertSessionIsolated { InboxSubject(it) }
 * ```
 *
 * @param severalThreads true if the app can change its session or its state off the main thread. Three more scenarios run
 *   then; for an app that stays on the main thread they would report a problem it cannot have.
 * @param delivery what your client does with a response when the request was cancelled.
 * @param settleBudget virtual time the app gets to react to each step.
 */
public fun <S : Any> assertSessionIsolated(
    severalThreads: Boolean = false,
    delivery: DeliveryMode = DeliveryMode.SURVIVES_CANCELLATION,
    settleBudget: Duration = 30.seconds,
    subject: SubjectFactory<S>,
) {
    val backends = mutableListOf<ControlledBackend>()
    val check = SessionIsolationCheck(settleBudget) { environment ->
        backends += environment.backend
        subject.create(environment)
    }
    val results = Scenario.entries.filter { severalThreads || !it.needsTwoThreads }.associateWith { scenario ->
        (1..scenario.attempts).map { Judge.judge(check.run(scenario, delivery, it)) }.maxBy { it.verdict.badness }
    }
    val problems = results.filterValues { it.verdict != Verdict.PASS }.entries.sortedByDescending { it.value.verdict.badness }
    if (problems.isEmpty()) return
    val failed = problems.count { it.value.verdict == Verdict.FAIL }
    throw AssertionError(
        buildString {
            append("Session isolation: ${results.size - problems.size} of ${results.size} scenarios passed")
            append(if (failed == 0) ", the others could not be decided." else ", $failed failed.")
            if (backends.any { it.askedFromOutside }) append("\n\n$OUTSIDE")
            for ((scenario, judgement) in problems) append("\n\n${judgement.verdict} $scenario: ${scenario.title}\n  ${judgement.reason}")
        },
    )
}

private const val OUTSIDE =
    "First of all: the app asked for data from a coroutine outside environment.scope, so the test could not follow all of its work.\n" +
        "An ordinary viewModelScope does that. Hand the ViewModel the scope of the test, as in ViewModel(scope):\n" +
        "https://github.com/AhmedSec8/android-session-isolation/blob/main/docs/METHOD.md#an-ordinary-viewmodel"

private val Verdict.badness: Int get() = listOf(Verdict.PASS, Verdict.INCONCLUSIVE, Verdict.FAIL).indexOf(this)

private val Judgement.reason: String
    get() = gravestViolation?.let { "${it.kind.explanation}\n  The state was: ${it.stateText}" }
        ?: gaps.joinToString("\n  ") { it.explanation }
