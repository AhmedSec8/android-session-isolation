package com.ahmedsec8.sessionisolation.evidence

import com.ahmedsec8.sessionisolation.report.IsolationReport
import com.ahmedsec8.sessionisolation.report.SourceInfo
import com.ahmedsec8.sessionisolation.report.SubjectRole
import com.ahmedsec8.sessionisolation.report.UiStatus
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.system.exitProcess

/** Runs the matrix, writes the reports and exits with 1 if a verdict is not the predicted one or a requested UI run did not pass. */
fun main(args: Array<String>) {
    val options = args.associate { it.substringBefore('=') to it.substringAfter('=', "") }
    val projectRoot = Path(options["--project"] ?: ".")
    val output = Path(options["--output"] ?: "build/session-isolation")
    fun results(option: String): Path? = options[option]?.takeIf { it.isNotEmpty() }?.let(::Path)

    val uiRuns = listOf(
        "Android device or emulator" to results("--device-results"),
        "Robolectric (Android code on the JVM, no device)" to results("--robolectric-results"),
    )
    val report = IsolationReport(
        source = readSource(projectRoot),
        runtime = "Java ${System.getProperty("java.version")}, Kotlin ${KotlinVersion.CURRENT}, ${System.getProperty("os.name")}",
        checks = MATRIX.flatMap { row -> ScenarioAttempt.all.map(row::check) },
        uiEvidence = uiRuns.map { (environment, directory) -> readUiEvidence(environment, directory) },
    )
    output.createDirectories()
    output.resolve("report.json").writeText(report.toJson())
    output.resolve("report.html").writeText(report.toHtml())

    println(summary(report))
    println("\nReport: ${output.toAbsolutePath().normalize().resolve("report.html")}")
    // The test task can succeed without running a single test, for example when the app cannot be installed.
    val missing = uiRuns.zip(report.uiEvidence).filter { (run, evidence) -> run.second != null && evidence.status == UiStatus.NOT_RUN }
    missing.forEach { (run, _) -> println("ERROR: a UI run was requested but no test ran: ${run.first}") }
    if (!report.allAsExpected || missing.isNotEmpty()) exitProcess(1)
}

/** The two demo stores in full, and of the controls only what differs from its prediction. The report has the rest. */
private fun summary(report: IsolationReport): String = buildString {
    val (demo, controls) = report.checks.partition { it.subject.role != SubjectRole.CONTROL }
    fun verdict(role: SubjectRole, run: ScenarioAttempt) =
        demo.first { it.subject.role == role && ScenarioAttempt(it.trace.scenario, it.trace.attempt) == run }.judgement.verdict
    appendLine("%-26s%-16s%s".format("Scenario", SubjectRole.BEFORE_FIX.title, SubjectRole.AFTER_FIX.title))
    for (run in ScenarioAttempt.all) {
        appendLine("%-26s%-16s%s".format(run, verdict(SubjectRole.BEFORE_FIX, run), verdict(SubjectRole.AFTER_FIX, run)))
    }
    val wrong = report.checks.filterNot { it.asExpected }
    appendLine()
    appendLine("The version before the fix is meant to fail: that is how the test shows that it can.")
    appendLine("Controls: ${controls.size} runs of deliberately bad, correct and hidden variants")
    appendLine("Verdicts as predicted: ${report.checks.size - wrong.size} of ${report.checks.size}")
    for (check in wrong) {
        val run = ScenarioAttempt(check.trace.scenario, check.trace.attempt)
        appendLine("MISMATCH: ${check.subject.name}, $run: predicted ${check.expected}, observed ${check.judgement.verdict}")
    }
    appendLine()
    report.uiEvidence.forEach { appendLine("UI, ${it.environment}: ${it.status}") }
}.trimEnd()

/** The revision of this project's own checkout. A surrounding repository does not count. */
internal fun readSource(root: Path): SourceInfo {
    val none = SourceInfo(revision = null, uncommittedChanges = null)
    val topLevel = git(root, "rev-parse", "--show-toplevel") ?: return none
    if (Path(topLevel).toRealPath() != root.toRealPath()) return none
    val revision = git(root, "rev-parse", "HEAD") ?: return none
    return SourceInfo(revision, git(root, "status", "--porcelain")?.isNotEmpty())
}

private fun git(directory: Path, vararg arguments: String): String? = try {
    val process = ProcessBuilder(listOf("git", *arguments))
        .directory(directory.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val text = process.inputStream.bufferedReader().readText().trim()
    text.takeIf { process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0 }
} catch (_: IOException) {
    null // git is not installed
}
