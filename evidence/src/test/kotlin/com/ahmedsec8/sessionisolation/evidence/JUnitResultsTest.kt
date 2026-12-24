package com.ahmedsec8.sessionisolation.evidence

import com.ahmedsec8.sessionisolation.report.UiStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.xml.sax.SAXParseException

class JUnitResultsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun read(xml: String?) = readUiEvidence(
        "device",
        folder.root.toPath().also { if (xml != null) folder.newFile("TEST-x.xml").writeText(xml) },
    )

    private fun case(name: String, content: String = "", type: String = "com.ahmedsec8.sessiondemo.app.LateResponseUiTest") =
        "<testcase name=\"$name\" classname=\"$type\">$content</testcase>"

    @Test
    fun `tests that never touch the screen are not on-screen evidence`() {
        assertEquals(UiStatus.NOT_RUN, read("<testsuite>${case("a", type = "SomeUnitTest")}</testsuite>").status)
    }

    @Test
    fun `no directory, no files and no executed tests all mean not run`() {
        assertEquals(UiStatus.NOT_RUN, readUiEvidence("device", null).status)
        assertEquals(UiStatus.NOT_RUN, read(null).status)
        assertEquals(UiStatus.NOT_RUN, read("<testsuite>${case("a", "<skipped/>")}</testsuite>").status)
    }

    @Test
    fun `one failure fails the run`() {
        val evidence = read("<testsuite>${case("a")}${case("b", "<failure>x</failure>")}</testsuite>")
        assertEquals(UiStatus.FAILED, evidence.status)
    }

    @Test
    fun `device and time are carried into the note`() {
        val evidence = read(
            "<testsuite timestamp=\"2026-01-02T03:04:05\"><properties><property name=\"device\" value=\"pixel\"/></properties>" +
                "${case("a")}</testsuite>",
        )
        assertEquals(UiStatus.PASSED, evidence.status)
        assertTrue("pixel" in evidence.note && "2026-01-02T03:04:05" in evidence.note)
    }

    @Test
    fun `external entities are refused`() {
        assertThrows(SAXParseException::class.java) { read("<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><testsuite>&e;</testsuite>") }
    }
}
