package com.ahmedsec8.sessionisolation.clientreport

import org.xml.sax.SAXException
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.absolute
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.system.exitProcess

/** Writes a report from an existing record. Usage: --record=results.json [--language=ar|en|both] */
fun main(args: Array<String>) = reportErrors {
    val options = args.associate { it.substringBefore('=') to it.substringAfter('=', "") }
    val languages = Language.choice(options["--language"])
    val file = Path(requireNotNull(options["--record"]) { "Say which run: --record=<path to results.json>" }).absolute()
    readRecord(file)
    // The attachments and the pages are found relative to it, so a copy somewhere else is another run.
    require(file.name == "results.json") { "The record of a run is its results.json, not ${file.name}" }
    println("Report: ${ReportFolder(file.parent).writeReport(languages)}")
}

fun readRecord(file: Path): RunRecord {
    require(file.isRegularFile()) { "There is no file $file" }
    return RunRecord.parse(file.readText())
}

/** Prints the reason instead of a stack trace. The record of the run is untouched by any of these. */
fun reportErrors(block: () -> Unit) {
    try {
        block()
    } catch (rejected: IllegalArgumentException) {
        println("ERROR: ${rejected.message}")
        exitProcess(1)
    } catch (unreadable: IOException) {
        println("ERROR: Cannot read or write ${unreadable.message}")
        exitProcess(1)
    } catch (unreadable: SAXException) {
        println("ERROR: The page could not be read back: ${unreadable.message}. No report was written; the results are kept.")
        exitProcess(1)
    } catch (rejected: ReportRejected) {
        println("ERROR: ${rejected.message}")
        exitProcess(1)
    } catch (missing: MissingTranslation) {
        println("ERROR: ${missing.message}. No report was written; the results are kept.")
        exitProcess(1)
    }
}
