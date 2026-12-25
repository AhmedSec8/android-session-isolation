package com.ahmedsec8.sessionisolation.clientreport

import com.ahmedsec8.sessionisolation.DeliveryMode
import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.SessionIsolationCheck
import com.ahmedsec8.sessionisolation.SubjectFactory
import com.ahmedsec8.sessionisolation.Verdict
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs the scenarios on your own app and writes the client report. Call it from a test in your project. It reports a
 * failure in the report and does not throw, so the test that calls it stays green; assert the verdicts in another one.
 *
 * @param language `ar`, `en` or `both`. With both, the reader switches between them at the top of the page.
 * @param severalThreads true if the app can change its session or its state off the main thread. Three more scenarios run
 *   then; for an app that stays on the main thread they would report a problem it cannot have.
 * @param screenReadings a folder with `screen-*.json` files if the screen was read as well, see docs/METHOD.md.
 * @param retestOf the `results.json` of an earlier run of the same [project], to compare with.
 * @return the folder of the run.
 */
fun <S : Any> writeClientReport(
    project: String,
    version: String,
    language: String = "both",
    output: Path = Path("build/client-reports"),
    severalThreads: Boolean = false,
    screenReadings: Path? = null,
    retestOf: Path? = null,
    delivery: DeliveryMode = DeliveryMode.SURVIVES_CANCELLATION,
    settleBudget: Duration = 30.seconds,
    subject: SubjectFactory<S>,
): Path {
    val languages = Language.choice(language)
    require(project.isNotBlank() && version.isNotBlank()) { "The report has to name the project and its version" }
    val start = RunStart(OWN_APP)
    val screens = screenReadings?.let(::readScreenRuns).orEmpty()
    requireOneBuildOnOneDevice(screens.map { it.first }, version)

    val state = Scenario.entries.filter { severalThreads || !it.needsTwoThreads }.flatMap { scenario ->
        val role = if (scenario.planCase != null) Role.PRODUCT else Role.ADDITIONAL
        (1..scenario.attempts).map { attempt ->
            val trace = SessionIsolationCheck(settleBudget, subject).run(scenario, delivery, attempt)
            observeState(trace, OWN_APP, Subject(OWN_APP, role, Verdict.PASS))
        }
    }
    val screen = screens.map { (run, file) -> observeScreen(run, file, Subject(OWN_APP, Role.PRODUCT, Verdict.PASS), OWN_APP) }
    val unread = PLANNED_SCREEN_CASES - screen.map { it.observation.caseId }.toSet()
    val observed = state + screen +
        unread.map { notRun(it, Layer.SCREEN, OWN_APP, OWN_APP, if (screen.isEmpty()) REASON_NO_DEVICE else REASON_NOT_READ) }
    val record = RunRecord(
        start.runId, project, Build(version, OWN_APP), start.startedAt, start.timeZone, TEST_COMPUTER,
        screen.mapNotNull { it.screen?.device }.distinct(), OWN_APP, observed.map { it.observation }, observed.flatMap { it.files }.map { it.first },
        retestOf = retestOf?.let { compareWith(readEarlierRun(it), project, observed.map { result -> result.observation }) },
    )
    return writeRun(record, observed, output, languages)
}

/** The adapter and the build of an app that has only one of each. */
private const val OWN_APP = "app"

/** Writes the record first, then the pages, and says what came out. */
fun writeRun(record: RunRecord, observed: List<Observed>, output: Path, languages: List<Language>): Path {
    val folder = ReportFolder(output.toAbsolutePath().normalize().resolve(record.runId))
    folder.writeRecord(record, contentOf(observed))
    println("Record: ${folder.recordFile}")
    observed.maxOf { it.hidden }.takeIf { it > 0 }?.let { println("Private values such as e-mail addresses or tokens were replaced with \"hidden\".") }
    val report = folder.writeReport(languages)
    val supported = folder.supportedRecord()
    for ((layer, name) in listOf(Layer.STATE to "App memory", Layer.SCREEN to "Screen")) {
        val summary = LayerSummary(supported, layer)
        val further = if (summary.furtherChecks == 0) "" else ", ${summary.furtherPassed} of ${summary.furtherChecks} additional tests passed"
        println(if (summary.verdict == Verdict.NOT_RUN) "$name: not checked in this run" else "$name: ${summary.verdict}, ${summary.passed} of ${summary.planned.size} tests passed$further")
    }
    record.retestOf?.let { println("Compared with run ${it.runId}: ${it.cases.size} checks") }
    println("Report: $report")
    return folder.path
}
