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
 * @param delivery what your client does with a response when the request was cancelled. The default is the worst case, a
 *   client that delivers it all the same.
 * @param settleBudget virtual time the app gets to react to each step.
 * @param accepted what your app shows elsewhere or not at all, so that this state cannot tell:
 *   [EvidenceGap.LOADING_NOT_OBSERVED] without a loading indicator, [EvidenceGap.ERROR_NOT_OBSERVED] if errors go to a
 *   snackbar. No other gap can be accepted, because without the others nothing has been proven.
 */
public fun <S : Any> assertSessionIsolated(
    severalThreads: Boolean = false,
    delivery: DeliveryMode = DeliveryMode.SURVIVES_CANCELLATION,
    settleBudget: Duration = 30.seconds,
    accepted: Set<EvidenceGap> = emptySet(),
    subject: SubjectFactory<S>,
) {
    require(SHOWN_ELSEWHERE.containsAll(accepted)) { "Only $SHOWN_ELSEWHERE can be accepted" }
    val backends = mutableListOf<ControlledBackend>()
    val check = SessionIsolationCheck(settleBudget) { environment ->
        backends += environment.backend
        subject.create(environment)
    }
    fun run(scenarios: Collection<Scenario>, delivery: DeliveryMode) = scenarios.associateWith { scenario ->
        (1..scenario.attempts).map { Judge.judge(check.run(scenario, delivery, it)) }.maxBy { it.verdict.badness }
    }
    fun Judgement.isProblem() = verdict == Verdict.FAIL || !accepted.containsAll(gaps)
    val results = run(Scenario.entries.filter { severalThreads || !it.needsTwoThreads }, delivery)
    val problems = results.filterValues { it.isProblem() }.entries.sortedByDescending { it.value.verdict.badness }
    if (problems.isEmpty()) return
    val outside = backends.any { it.askedFromOutside }
    val cancelling = delivery == DeliveryMode.SURVIVES_CANCELLATION && run(problems.map { it.key }, DeliveryMode.HONOURS_CANCELLATION).values.none { it.isProblem() }
    val failed = problems.count { it.value.verdict == Verdict.FAIL }
    throw AssertionError(
        buildString {
            append("Session isolation: ${results.size - problems.size} of ${results.size} scenarios passed")
            append(if (failed == 0) ", the others could not be decided." else ", $failed failed.")
            if (outside) append("\n\n$OUTSIDE")
            if (cancelling) append("\n\n$CANCELLING")
            for ((scenario, judgement) in problems) append("\n\n${judgement.verdict} $scenario: ${scenario.title}\n  ${judgement.reason}")
        },
    )
}

private val SHOWN_ELSEWHERE = setOf(EvidenceGap.LOADING_NOT_OBSERVED, EvidenceGap.ERROR_NOT_OBSERVED)

private const val OUTSIDE =
    "First of all: the app asked for data from a coroutine outside environment.scope, so the test could not follow all of its work.\n" +
        "An ordinary viewModelScope does that. Name it to the test with environment.follow(model.viewModelScope):\n" +
        "https://github.com/AhmedSec8/android-session-isolation/blob/main/docs/METHOD.md#an-ordinary-viewmodel"

private const val CANCELLING =
    "This app cancels its requests at sign-out, and that would be enough with a client that then drops the answer. Retrofit and\n" +
        "Ktor do, a callback in a bridge of your own may not. If yours does, say so and all scenarios pass:\n" +
        "assertSessionIsolated(delivery = DeliveryMode.HONOURS_CANCELLATION) { … }"

private val Verdict.badness: Int get() = listOf(Verdict.PASS, Verdict.INCONCLUSIVE, Verdict.FAIL).indexOf(this)

private val Judgement.reason: String
    get() = gravestViolation?.let { "${it.kind.explanation}\n  The state was: ${it.stateText}" }
        ?: gaps.joinToString("\n  ") { it.explanation }
