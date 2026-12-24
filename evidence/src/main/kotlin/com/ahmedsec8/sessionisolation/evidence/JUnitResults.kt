package com.ahmedsec8.sessionisolation.evidence

import com.ahmedsec8.sessionisolation.report.UiEvidence
import com.ahmedsec8.sessionisolation.report.UiStatus
import com.ahmedsec8.sessionisolation.report.UiTest
import org.w3c.dom.Element
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.extension
import kotlin.io.path.inputStream
import kotlin.io.path.isDirectory
import kotlin.io.path.name

private const val UI_TEST_CLASS = "com.ahmedsec8.sessiondemo.app.LateResponseUiTest"

/** Turns the JUnit XML of a finished UI test run into report evidence. Other tests in the directory are ignored. */
fun readUiEvidence(environment: String, directory: Path?): UiEvidence {
    if (directory == null) {
        return UiEvidence(environment, UiStatus.NOT_RUN, emptyList(), "No results were supplied for this environment.")
    }
    val files = if (directory.isDirectory()) {
        Files.walk(directory).use { paths ->
            paths.filter { it.name.startsWith("TEST-") && it.extension == "xml" }.sorted().toList()
        }
    } else {
        emptyList()
    }
    val suites = files.map(::parseSuite).filter { it.tests.isNotEmpty() }
    val tests = suites.flatMap { it.tests }
    val status = when {
        tests.none { it.status != UiStatus.NOT_RUN } -> UiStatus.NOT_RUN
        tests.any { it.status == UiStatus.FAILED } -> UiStatus.FAILED
        else -> UiStatus.PASSED
    }
    val note = if (tests.isEmpty()) "No test results were found." else
        suites.mapNotNull { it.device }.distinct().joinToString().ifEmpty { "No device" } +
            ", finished " + suites.mapNotNull { it.timestamp }.maxOrNull().orEmpty().ifEmpty { "at an unrecorded time" }
    return UiEvidence(environment, status, tests, note)
}

private class Suite(val device: String?, val timestamp: String?, val tests: List<UiTest>)

private fun parseSuite(file: Path): Suite {
    val factory = DocumentBuilderFactory.newInstance().apply {
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }
    val root = file.inputStream().use { factory.newDocumentBuilder().parse(it) }.documentElement
    val device = root.children("property").firstOrNull { it.getAttribute("name") == "device" }?.getAttribute("value")
    val tests = root.children("testcase").filter { it.getAttribute("classname") == UI_TEST_CLASS }.map { case ->
        val status = when {
            case.children("failure").isNotEmpty() || case.children("error").isNotEmpty() -> UiStatus.FAILED
            case.children("skipped").isNotEmpty() -> UiStatus.NOT_RUN
            else -> UiStatus.PASSED
        }
        UiTest(case.getAttribute("name"), status)
    }
    val timestamp = (listOf(root) + root.children("testsuite")).map { it.getAttribute("timestamp") }.firstOrNull { it.isNotEmpty() }
    return Suite(device, timestamp, tests)
}

private fun Element.children(tag: String): List<Element> =
    getElementsByTagName(tag).let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }
