package com.ahmedsec8.sessionisolation.clientreport

import kotlin.io.path.Path
import kotlin.io.path.absolute
import kotlin.system.exitProcess

/** Writes reports from an existing record. Usage: --record=results.json --language=ar|en|both */
fun main(args: Array<String>) = reportErrors {
    val options = args.associate { it.substringBefore('=') to it.substringAfter('=', "") }
    val languages = Language.choice(options["--language"])
    val folder = ReportFolder(Path(requireNotNull(options["--record"]) { "Say which run: --record=<path to results.json>" }).absolute().parent)
    folder.writeReports(languages).forEach { println("Report: $it") }
}

/** Prints the reason instead of a stack trace. The record of the run is untouched by any of these. */
fun reportErrors(block: () -> Unit) {
    try {
        block()
    } catch (rejected: IllegalArgumentException) {
        println("ERROR: ${rejected.message}")
        exitProcess(1)
    } catch (rejected: ReportRejected) {
        println("ERROR: ${rejected.message}")
        exitProcess(1)
    } catch (missing: MissingTranslation) {
        println("ERROR: ${missing.message}. No report was written; the results are kept.")
        exitProcess(1)
    }
}
