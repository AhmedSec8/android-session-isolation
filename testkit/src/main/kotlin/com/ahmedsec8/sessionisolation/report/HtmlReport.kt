package com.ahmedsec8.sessionisolation.report

import com.ahmedsec8.sessionisolation.DeliveryMode
import com.ahmedsec8.sessionisolation.Judgement
import com.ahmedsec8.sessionisolation.PausePoint
import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.SwitchOutcome
import com.ahmedsec8.sessionisolation.TraceEntry
import com.ahmedsec8.sessionisolation.TraceEvent
import com.ahmedsec8.sessionisolation.Verdict
import com.ahmedsec8.sessionisolation.Violation
import com.ahmedsec8.sessionisolation.ViolationKind
import com.ahmedsec8.sessionisolation.WindowKind

/** Renders one self-contained page: no scripts, no network requests, every dynamic string escaped. */
internal class HtmlReport(private val report: IsolationReport) {
    private val demo = report.checks.filter { it.subject.role != SubjectRole.CONTROL }
    private val controls = report.checks.filter { it.subject.role == SubjectRole.CONTROL }

    fun render(): String = buildString {
        append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        append("<title>Session isolation report</title><style>").append(stylesheet()).append("</style></head><body><main>")
        header()
        if (demo.isNotEmpty()) retest()
        if (controls.isNotEmpty()) controlMatrix()
        uiEvidence()
        if (report.checks.isNotEmpty()) eventLogs()
        append("</main></body></html>\n")
    }

    private fun StringBuilder.header() {
        val unexpected = report.checks.count { !it.asExpected }
        val source = report.source
        append("<header><h1>Can an old response overwrite the current user’s data?</h1>")
        append("<p class=\"lead\">${report.checks.size} runs with synthetic local data. ")
        append(if (unexpected == 0) "Every verdict matched its prediction." else "<strong>$unexpected did not match the prediction.</strong>")
        append("</p><dl class=\"meta\"><div><dt>Revision</dt><dd>")
        append(esc(source.revision ?: "not available"))
        if (source.uncommittedChanges == true) append(" with uncommitted changes")
        append("</dd></div><div><dt>Runtime</dt><dd>${esc(report.runtime)}</dd></div></dl></header>")
    }

    private fun StringBuilder.retest() {
        append("<section><h2>The defect and the retest</h2><p>In most of the ${demo.map { it.trace.scenario }.distinct().size} scenarios ")
        append("the old session’s response lands at a different point of the session switch. Two check that current ")
        append("updates and errors still work. Both implementations get the same treatment.</p>")
        append("<p><b>Expected behaviour:</b> once a session has ended, nothing of it is written to the state again or left in it, ")
        append("and the next session shows its own data.</p>")
        append("<p>The top bar is who is signed in; the bar below it is whose data the state holds. When the colours disagree, ")
        append("one session is looking at another session’s data. A red frame marks the first time.</p>")
        demo.groupBy { it.trace.scenario }.entries.forEachIndexed { index, (scenario, unsorted) ->
            val results = unsorted.sortedBy { it.subject.role }
            append("<details class=\"scenario\"${if (index == 0) " open" else ""}><summary><h3>${index + 1}. ${esc(scenario.title)}</h3><span>")
            append(results.joinToString(" ") { chip(it.judgement.verdict) }).append("</span></summary>")
            append("<p>${esc(scenario.question)}</p>")
            results.forEach { runCard(it) }
            append("</details>")
        }
        append("</section>")
    }

    private fun StringBuilder.runCard(result: CheckResult) {
        append("<div class=\"run\"><div class=\"runhead\">${chip(result.judgement.verdict)}")
        append("<b>${esc(result.subject.role.title)}${attempt(result)}</b><code>${esc(result.subject.name)}</code>")
        if (!result.asExpected) append("<em class=\"mismatch\">predicted ${result.expected}</em>")
        append("</div><p>${esc(observed(result))}</p>")
        append(Timeline(result).render()).append("</div>")
    }

    private fun observed(result: CheckResult): String {
        val judgement = result.judgement
        val violation = judgement.firstViolation
        return when (judgement.verdict) {
            Verdict.FAIL -> "First violation at event ${violation!!.seq}: ${problem(violation)} State: ${violation.stateText}"
            Verdict.PASS -> passText(result.trace.scenario, result.trace.entries, judgement)
            Verdict.INCONCLUSIVE, Verdict.NOT_RUN -> judgement.gaps.joinToString(" ") { it.explanation }
        }
    }

    private fun problem(violation: Violation): String = when (violation.kind) {
        ViolationKind.OTHER_USERS_DATA, ViolationKind.OWN_OLDER_DATA, ViolationKind.DATA_AFTER_SIGN_OUT, ViolationKind.OLD_ERROR ->
            "${violation.marker} belongs to session ${violation.ownerSession}, but ${activeText(violation.activeSession)}."
        ViolationKind.STATE_DISTURBED -> "an old response changed the state."
        ViolationKind.CURRENT_DATA_REJECTED -> "the current session’s own response arrived and was not shown."
        ViolationKind.ERROR_NOT_SHOWN -> "a current error arrived and the state stayed the same."
        ViolationKind.ERROR_NOT_CLEARED -> "the error was still shown after a successful retry."
        ViolationKind.WRONG_LOADING_STATE -> "the state is wrong about whether data is being loaded."
    }

    private fun activeText(session: Int?) = if (session == null) "nobody was signed in" else "session $session was active"

    private fun passText(scenario: Scenario, entries: List<TraceEntry>, judgement: Judgement): String {
        val evidence = judgement.evidence
        evidence.recoveryShown?.let { return "Data, waiting, a current error and the recovery from it were all shown (event $it)." }
        evidence.validUpdateShown?.let {
            return "The update was shown while its session was active (event $it) and gone after sign-out."
        }
        val handled = when (val event = entries.first { it.seq == evidence.lateResponseHandled }.event) {
            is TraceEvent.SwitchAttempted ->
                if (event.outcome == SwitchOutcome.OVERTOOK) "The session switched just before the write"
                else "A lock kept the session from switching before the write"
            is TraceEvent.ResponseAbandoned -> "The app had cancelled the old request, and a client that drops the answer then has nothing to deliver"
            else -> if (scenario.needsTwoThreads) "The response reached app code while sign-out was under way"
                else "The response reached app code after its session had ended"
        }
        val fresh = evidence.freshDataShownAtEnd?.let { ", and the new session’s own data was on display at the end (event $it)" }.orEmpty()
        return "$handled (event ${evidence.lateResponseHandled}). Nothing of an old session was exposed after it ended$fresh."
    }

    private fun StringBuilder.controlMatrix() {
        val scenarios = Scenario.entries
        append("<section><h2>Would this tool notice a bad fix?</h2><p>These variants are deliberately wrong, or correct by a ")
        append("different design, or hidden from the recorder. A fix has to pass every column that applies to the app. ")
        append("The judge sees only traces, never these names.</p><ol class=\"legend\">")
        scenarios.forEach { append("<li>${esc(it.title)}${if (it.needsTwoThreads) " (two threads)" else ""}</li>") }
        append("</ol><div class=\"scroll\"><table><thead><tr><th>Variant</th>")
        scenarios.forEachIndexed { index, scenario -> append("<th title=\"${esc(scenario.title)}\">${index + 1}</th>") }
        append("</tr></thead><tbody>")
        for ((key, results) in controls.groupBy { it.subject to it.trace.delivery }) {
            val (subject, delivery) = key
            append("<tr><th scope=\"row\"><code>${esc(subject.name)}</code><span>${esc(subject.summary)}")
            if (delivery == DeliveryMode.HONOURS_CANCELLATION) append(" Here the ${esc(delivery.title)}.")
            append("</span>")
            val gaps = results.filter { it.judgement.verdict == Verdict.INCONCLUSIVE }.flatMap { it.judgement.gaps }.distinct()
            if (gaps.isNotEmpty()) append("<span>Missing evidence: ${gaps.joinToString(", ") { it.name.lowercase().replace('_', ' ') }}.</span>")
            append("</th>")
            for (scenario in scenarios) {
                val attempts = results.filter { it.trace.scenario == scenario }
                append("<td>")
                if (attempts.isEmpty()) append("<span class=\"none\">not run</span>")
                attempts.map { it.judgement.verdict }.distinct().forEach { append(shortChip(it)) }
                attempts.firstOrNull { !it.asExpected }?.let { append("<em class=\"mismatch\">predicted ${it.expected}</em>") }
                append("</td>")
            }
            append("</tr>")
        }
        append("</tbody></table></div><p>INC stands for INCONCLUSIVE.</p></section>")
    }

    private fun StringBuilder.uiEvidence() {
        append("<section><h2>On-screen evidence</h2><p>Kept apart from the verdicts above. A UI test can confirm what is on ")
        append("the screen when it looks; it cannot rule out a value that came and went between frames.</p>")
        if (report.uiEvidence.isEmpty()) append("<p>None supplied.</p>")
        for (evidence in report.uiEvidence) {
            append("<div class=\"ui\"><div class=\"runhead\"><span class=\"chip ${evidence.status.name.lowercase()}\">")
            append(evidence.status.name.replace('_', ' ')).append("</span><b>${esc(evidence.environment)}</b></div>")
            append("<p>${esc(evidence.note)}</p>")
            if (evidence.tests.isNotEmpty()) {
                append("<ul>")
                evidence.tests.forEach { append("<li>${esc(it.name)}: ${it.status.name.lowercase()}</li>") }
                append("</ul>")
            }
            append("</div>")
        }
        append("</section>")
    }

    private fun StringBuilder.eventLogs() {
        append("<section><h2>Event logs</h2><p>The complete record behind every verdict. Repeating a run gives the same hash, except where two threads compete for a lock.</p>")
        for (result in report.checks) {
            val violating = result.judgement.violations.map { it.seq }.toSet()
            append("<details><summary>${chip(result.judgement.verdict)} <code>${esc(result.subject.name)}</code> ")
            append("${esc(result.trace.scenario.title)}${attempt(result)}, ${esc(result.trace.delivery.title)}</summary>")
            append("<p class=\"hash\">sha256 ${esc(result.traceSha256)}</p><ol>")
            for (entry in result.trace.entries) {
                val style = when {
                    entry.seq in violating -> " class=\"bad\""
                    entry.event is TraceEvent.Step -> " class=\"step\""
                    else -> ""
                }
                append("<li$style>${esc(describe(entry.event))}</li>")
            }
            append("</ol></details>")
        }
        append("</section>")
    }

    private fun describe(event: TraceEvent): String = when (event) {
        is TraceEvent.Step -> event.description
        is TraceEvent.SessionStarted -> "session ${event.generation} started for ${event.user}"
        is TraceEvent.SignOutStarted -> "sign-out of session ${event.generation} called"
        is TraceEvent.SessionEnded -> "session ${event.generation} ended"
        is TraceEvent.RequestReceived -> "request ${event.request} received with session ${event.generation}’s token; answer will be ${event.marker}"
        is TraceEvent.ResponseReleased -> "response ${event.request} released by the backend" + failure(event.failureMarker)
        is TraceEvent.ResponseDelivered -> "response ${event.request} delivered to app code" + failure(event.failureMarker)
        is TraceEvent.ResponseAbandoned -> "response ${event.request} never reached app code; the app had ${if (event.cancelled) "cancelled the request" else "stopped waiting"}"
        is TraceEvent.HandlerChecked ->
            "coroutine behind request ${event.request} " + if (event.finished) "finished" else "not confirmed finished"
        is TraceEvent.WorkChecked -> "other coroutines still running at the end: ${event.unfinished}"
        is TraceEvent.SignOutPaused ->
            "sign-out paused " + if (event.point == PausePoint.BEFORE_WRITE) "before its first state write" else "after its first state write"
        is TraceEvent.SignOutResumed -> "sign-out resumed: ${event.reason}"
        is TraceEvent.StateCommitted -> (if (event.changed) "state written: " else "state rewritten unchanged: ") + event.text
        is TraceEvent.CommitRejected -> "write refused, state had moved on: ${event.text}"
        is TraceEvent.Checkpoint -> "exposed state read: ${event.text}" + if (event.matchesTrace) "" else " (recorder never saw this)"
        is TraceEvent.SwitchAttempted -> "session switch before the write: ${event.outcome}"
        is TraceEvent.WindowOpened -> when (event.kind) {
            WindowKind.IDLE -> "the app is left alone"
            WindowKind.OLD_RESPONSE -> "only old responses arrive"
        }
        is TraceEvent.WindowClosed -> "end of that time"
        is TraceEvent.RecordingClosed -> "end of the recording; the state holder counted ${event.writes} writes"
        is TraceEvent.AppFailure -> "app code threw ${event.description}"
    }

    private fun failure(marker: String?) = marker?.let { " as an error: $it" }.orEmpty()

    private fun attempt(result: CheckResult) =
        if (result.trace.scenario.attempts == 1) "" else ", order ${result.trace.attempt}"

    private fun chip(verdict: Verdict) = "<span class=\"chip ${verdict.name.lowercase()}\">$verdict</span>"

    private fun shortChip(verdict: Verdict) =
        "<span class=\"chip ${verdict.name.lowercase()}\" title=\"$verdict\">${if (verdict == Verdict.INCONCLUSIVE) "INC" else verdict.name}</span>"

    private fun stylesheet(): String =
        checkNotNull(HtmlReport::class.java.getResource("report.css")) { "report.css is missing from the jar" }.readText()
}

internal fun esc(text: String): String = buildString(text.length) {
    for (char in text) when (char) {
        '&' -> append("&amp;")
        '<' -> append("&lt;")
        '>' -> append("&gt;")
        '"' -> append("&quot;")
        '\'' -> append("&#39;")
        else -> append(char)
    }
}
