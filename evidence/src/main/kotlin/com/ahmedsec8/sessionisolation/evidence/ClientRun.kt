package com.ahmedsec8.sessionisolation.evidence

import com.ahmedsec8.sessiondemo.GenerationGuardedSessionStore
import com.ahmedsec8.sessiondemo.StaleAcceptingSessionStore
import com.ahmedsec8.sessiondemo.reduceByMerging
import com.ahmedsec8.sessiondemo.reduceBySession
import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.SessionIsolationCheck
import com.ahmedsec8.sessionisolation.Verdict
import com.ahmedsec8.sessionisolation.clientreport.Build
import com.ahmedsec8.sessionisolation.clientreport.Language
import com.ahmedsec8.sessionisolation.clientreport.Layer
import com.ahmedsec8.sessionisolation.clientreport.LayerSummary
import com.ahmedsec8.sessionisolation.clientreport.Observed
import com.ahmedsec8.sessionisolation.clientreport.PLANNED_SCREEN_CASES
import com.ahmedsec8.sessionisolation.clientreport.REASON_NOT_READ
import com.ahmedsec8.sessionisolation.clientreport.REASON_NO_DEVICE
import com.ahmedsec8.sessionisolation.clientreport.ReportFolder
import com.ahmedsec8.sessionisolation.clientreport.Role
import com.ahmedsec8.sessionisolation.clientreport.RunRecord
import com.ahmedsec8.sessionisolation.clientreport.RunStart
import com.ahmedsec8.sessionisolation.clientreport.Subject
import com.ahmedsec8.sessionisolation.clientreport.TEST_COMPUTER
import com.ahmedsec8.sessionisolation.clientreport.ToolChecks
import com.ahmedsec8.sessionisolation.clientreport.compareWith
import com.ahmedsec8.sessionisolation.clientreport.contentOf
import com.ahmedsec8.sessionisolation.clientreport.notRun
import com.ahmedsec8.sessionisolation.clientreport.observeScreen
import com.ahmedsec8.sessionisolation.clientreport.observeState
import com.ahmedsec8.sessionisolation.clientreport.readScreenRuns
import com.ahmedsec8.sessionisolation.clientreport.reportErrors
import com.ahmedsec8.sessionisolation.clientreport.requireOneBuildOnOneDevice
import kotlin.io.path.Path
import kotlin.io.path.readText

private const val PROJECT = "android-session-isolation"
private const val CARD = "profile-card"
private const val LIST = "message-list"

/** The two builds of the demo app. Only one of them is under test at a time. */
private enum class DemoBuild(val variant: String, val store: StoreConstructor, val list: () -> MessageListFactory) {
    FIXED("fixed", ::GenerationGuardedSessionStore, { MessageListSubject.factory(::reduceBySession) }),
    VULNERABLE("vulnerable", ::StaleAcceptingSessionStore, { MessageListSubject.factory(::reduceByMerging) }),
    ;

    fun card(run: ScenarioAttempt, role: Role, expected: Verdict): Observed = observeState(
        SessionIsolationCheck(factory = StoreSubject.factory(store)).run(run.scenario, attempt = run.attempt),
        CARD, Subject(variant, role, expected),
    )

    fun messages(run: ScenarioAttempt, role: Role, expected: Verdict): Observed = observeState(
        SessionIsolationCheck(factory = list()).run(run.scenario, attempt = run.attempt), LIST, Subject(variant, role, expected),
    )
}

private val COMPARED = listOf(Scenario.AFTER_NEXT_LOAD, Scenario.SAME_USER_AFTER_LOAD, Scenario.WHILE_SIGNED_OUT).map { ScenarioAttempt(it, 1) }
private val ON_THE_LIST = listOf(Scenario.AFTER_NEXT_LOAD, Scenario.WHILE_SIGNED_OUT).map { ScenarioAttempt(it, 1) }

/** Runs the planned cases on the demo app and writes a client report in the language the client asked for. */
fun main(args: Array<String>) = reportErrors {
    val options = args.associate { it.substringBefore('=') to it.substringAfter('=', "") }
    fun option(name: String): String? = options[name]?.takeIf { it.isNotEmpty() }

    val languages = Language.choice(option("--language"))
    val product = DemoBuild.entries.firstOrNull { it.variant == (option("--subject") ?: "fixed") }
    requireNotNull(product) { "Unknown build \"${option("--subject")}\". Use fixed or vulnerable" }
    val start = RunStart(product.variant)

    val screenRuns = option("--screen")?.let { readScreenRuns(Path(it)) }.orEmpty()
    requireOneBuildOnOneDevice(screenRuns.map { it.first }, option("--version"))
    val ownScreenRuns = screenRuns.filter { it.first.variant == product.variant }
    val reasonNotRead = if (ownScreenRuns.isEmpty()) REASON_NO_DEVICE else REASON_NOT_READ
    val observed = buildList {
        ScenarioAttempt.all.forEach { add(product.card(it, if (it.scenario.planCase != null) Role.PRODUCT else Role.ADDITIONAL, Verdict.PASS)) }
        ON_THE_LIST.forEach { add(product.messages(it, Role.PRODUCT, Verdict.PASS)) }
        for ((run, file) in ownScreenRuns) add(observeScreen(run, file, Subject(product.variant, Role.PRODUCT, Verdict.PASS)))
        (PLANNED_SCREEN_CASES - ownScreenRuns.map { it.first.caseId }.toSet())
            .forEach { add(notRun(it, Layer.SCREEN, CARD, product.variant, reasonNotRead)) }
        if (product == DemoBuild.FIXED) {
            COMPARED.forEach { add(DemoBuild.VULNERABLE.card(it, Role.COMPARISON, Verdict.FAIL)) }
            ON_THE_LIST.forEach { add(DemoBuild.VULNERABLE.messages(it, Role.COMPARISON, Verdict.FAIL)) }
            for ((run, file) in screenRuns.filter { it.first.variant == DemoBuild.VULNERABLE.variant }) {
                add(observeScreen(run, file, Subject(run.variant, Role.COMPARISON, Verdict.FAIL)))
            }
        }
    }
    val observations = observed.map { it.observation }
    val predictions = MATRIX.flatMap { row -> ScenarioAttempt.all.map(row::check) }
    val source = readSource(Path(option("--project") ?: "."))
    val record = RunRecord(
        runId = start.runId,
        project = PROJECT,
        build = Build(option("--version") ?: "unknown", product.variant, source.revision, source.uncommittedChanges),
        startedAt = start.startedAt,
        timeZone = start.timeZone,
        environment = TEST_COMPUTER,
        devices = screenRuns.map { it.first.device }.distinct(),
        mainAdapter = CARD,
        observations = observations,
        attachments = observed.flatMap { it.files }.map { it.first },
        toolChecks = ToolChecks(predictions.size, predictions.count { it.asExpected }),
        retestOf = option("--retest-of")?.let { compareWith(RunRecord.parse(Path(it).readText()), PROJECT, observations) },
        repeatCommand = "./gradlew clientReport" + if (product == DemoBuild.FIXED) "" else " -Psubject=${product.variant}",
    )
    val folder = ReportFolder(Path(option("--output") ?: "build/client-reports").resolve(record.runId))
    folder.writeRecord(record, contentOf(observed))
    println("Record: ${folder.recordFile}")
    val reports = folder.writeReports(languages)

    for (layer in Layer.entries) {
        val summary = LayerSummary(folder.supportedRecord(), layer)
        val further = if (summary.furtherChecks == 0) "" else ", ${summary.furtherPassed} of ${summary.furtherChecks} further checks passed"
        println("$layer: ${summary.verdict}, ${summary.passed} of ${summary.planned.size} planned cases passed$further")
    }
    reports.forEach { println("Report: $it") }
}
