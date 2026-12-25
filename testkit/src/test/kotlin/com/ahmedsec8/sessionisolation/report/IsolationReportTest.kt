package com.ahmedsec8.sessionisolation.report

import com.ahmedsec8.sessionisolation.DeliveryMode
import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.Trace
import com.ahmedsec8.sessionisolation.TraceEntry
import com.ahmedsec8.sessionisolation.TraceEvent
import com.ahmedsec8.sessionisolation.Verdict
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IsolationReportTest {
    private val hostile = "<script>alert('x')</script>\"&"

    private fun report(expected: Verdict, ui: List<UiEvidence> = emptyList()): IsolationReport {
        val events = listOf(TraceEvent.StateCommitted(hostile, emptyList(), true), TraceEvent.Checkpoint(hostile, emptyList(), true))
        val trace = Trace(
            Scenario.AFTER_NEXT_LOAD, DeliveryMode.SURVIVES_CANCELLATION,
            events.mapIndexed { index, event -> TraceEntry(index + 1, event) },
        )
        val subject = SubjectInfo(hostile, SubjectRole.BEFORE_FIX, hostile)
        return IsolationReport(SourceInfo(hostile, null), hostile, listOf(CheckResult.of(subject, expected, trace)), ui)
    }

    @Test
    fun `text from the app under test cannot become markup`() {
        val html = report(Verdict.INCONCLUSIVE, listOf(UiEvidence(hostile, UiStatus.PASSED, listOf(UiTest(hostile, UiStatus.PASSED)), hostile))).toHtml()
        assertFalse("<script" in html)
        assertTrue("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;&quot;&amp;" in html)
    }

    @Test
    fun `neither can a report that somebody else has written`() {
        val received = report(Verdict.INCONCLUSIVE).let { it.copy(checks = it.checks.map { one -> one.copy(traceSha256 = hostile) }) }
        assertFalse("<script" in Json.decodeFromString(IsolationReport.serializer(), received.toJson()).toHtml())
    }

    @Test
    fun `json reads back to the same report`() {
        val report = report(Verdict.INCONCLUSIVE)
        assertEquals(report, Json.decodeFromString(IsolationReport.serializer(), report.toJson()))
        assertEquals(2, report.schemaVersion)
    }

    @Test
    fun `a report written by version 1 is still readable`() {
        val text = checkNotNull(javaClass.getResource("/report-v1.json")).readText()
        val old = Json.decodeFromString(IsolationReport.serializer(), text)
        assertEquals(1, old.schemaVersion)
        assertEquals(listOf(Verdict.FAIL, Verdict.PASS), old.checks.map { it.judgement.verdict })
        assertTrue("First violation at event" in old.toHtml())
    }

    @Test
    fun `a verdict that differs from its prediction is never reported as expected`() {
        assertTrue(report(Verdict.INCONCLUSIVE).allAsExpected)
        assertFalse(report(Verdict.PASS).allAsExpected)
        assertTrue("predicted PASS" in report(Verdict.PASS).toHtml())
    }

    @Test
    fun `a failed UI run fails the report, a missing one is shown as not run`() {
        assertFalse(report(Verdict.INCONCLUSIVE, listOf(UiEvidence("device", UiStatus.FAILED, emptyList(), ""))).allAsExpected)
        val missing = report(Verdict.INCONCLUSIVE, listOf(UiEvidence("device", UiStatus.NOT_RUN, emptyList(), "")))
        assertTrue(missing.allAsExpected)
        assertTrue("NOT RUN" in missing.toHtml())
    }
}
