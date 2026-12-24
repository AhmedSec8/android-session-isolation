package com.ahmedsec8.sessionisolation.clientreport

import com.ahmedsec8.sessionisolation.Verdict
import java.time.OffsetDateTime
import kotlin.io.path.Path

/**
 * A report for an app whose code is not available: someone went through the steps and wrote down what the screen showed.
 *
 * Usage: --readings=folder --project=name --language=ar|en|both --output=folder [--retest-of=results.json]
 */
fun main(args: Array<String>) = reportErrors {
    val options = args.associate { it.substringBefore('=') to it.substringAfter('=', "") }
    val languages = Language.choice(options["--language"])
    val runs = readScreenRuns(Path(options.getValue("--readings")))
    require(runs.isNotEmpty()) { "There is no screen-*.json in ${options["--readings"]}" }
    val app = runs.first().first.app
    val variant = runs.first().first.variant
    val adapter = runs.first().first.adapter
    requireOneBuildOnOneDevice(runs.map { it.first })
    require(runs.all { (run, _) -> run.app == app && run.variant == variant }) { "All readings must come from the same build" }

    val observed = runs.map { (run, file) -> observeScreen(run, file, Subject(variant, Role.PRODUCT, Verdict.PASS)) }
    val seen = observed.map { it.observation.caseId }
    val all = observed +
        PLANNED_CASES.map { notRun(it, Layer.STATE, adapter, variant, REASON_NO_CODE) } +
        (PLANNED_SCREEN_CASES - seen.toSet()).map { notRun(it, Layer.SCREEN, adapter, variant, REASON_NOT_READ) }
    val project = requireNotNull(options["--project"]?.takeIf { it.isNotBlank() }) { "Name the project: --project=<name>" }
    val first = runs.map { OffsetDateTime.parse(it.first.recordedAt) }.min()
    val record = RunRecord(
        RunStart(variant).runId, project, Build(app.version, variant), first.toString(), "UTC${first.offset}",
        TEST_COMPUTER, runs.map { it.first.device }.distinct(), adapter, all.map { it.observation }, all.flatMap { it.files }.map { it.first },
        retestOf = options["--retest-of"]?.takeIf { it.isNotEmpty() }?.let { earlier -> compareWith(readRecord(Path(earlier)), project, all.map { it.observation }) },
    )
    writeRun(record, all, Path(options.getValue("--output")), languages)
}
