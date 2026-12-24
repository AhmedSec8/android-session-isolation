package com.ahmedsec8.sessionisolation.clientreport

import com.ahmedsec8.sessionisolation.Verdict
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * One run on disk: `results.json`, its attachments, and the report.
 *
 * The record is written first and never depends on a report. If a text is missing or a page contradicts the record, the
 * results stay and no report is written.
 */
class ReportFolder(val path: Path) {
    val recordFile: Path get() = path.resolve("results.json")

    /** @param attachments the content by id. What is missing here is recorded as missing. */
    fun writeRecord(record: RunRecord, attachments: Map<String, ByteArray>) {
        path.createDirectories()
        for (file in record.attachments) {
            val content = attachments[file.id] ?: continue
            path.resolve(file.path).apply { parent.createDirectories() }.writeBytes(content)
        }
        recordFile.writeText(record.withoutProofFrom(record.attachments.map { it.id }.toSet() - attachments.keys).toJson())
    }

    /**
     * The record as far as its evidence still supports it: every attached recording is judged again, and results whose
     * files are gone lose their PASS.
     */
    fun supportedRecord(): RunRecord {
        val record = RunRecord.parse(recordFile.readText())
        require(record.contractVersion == RunRecord.CONTRACT_VERSION) {
            "The verdicts were made under rules ${record.contractVersion}. This version explains rules ${RunRecord.CONTRACT_VERSION}"
        }
        record.requireCompleteCases()
        val files = record.attachments.associateBy { it.id }
        for (observation in record.observations.filter { it.verdict != Verdict.NOT_RUN }) {
            val recording = observation.evidence.map(files::getValue).filter { it.kind != AttachmentKind.SCREENSHOT }
            require(recording.size == 1) { "${observation.key} has a verdict and no recording to support it" }
            if (!isIntact(recording.single())) continue
            val judged = judgeAgain(observation, path.resolve(recording.single().path).readText())
            require(observation == if (REASON_FILE_MISSING in observation.missing) judged.withoutProof() else judged) {
                "The record says ${observation.verdict} (${observation.reasonCode}) for ${observation.key}, " +
                    "its recording proves ${judged.verdict} (${judged.reasonCode})"
            }
        }
        return record.withoutProofFrom(lostFiles(record))
    }

    private fun lostFiles(record: RunRecord) = record.attachments.filterNot(::isIntact).map { it.id }.toSet()

    /** @return the report: one file that needs no other file, whether it has one language or both. */
    fun writeReport(
        languages: List<Language>,
        dictionaries: (Language) -> Dictionary = Dictionary::load,
    ): Path {
        val checked = supportedRecord()
        val lost = lostFiles(checked)
        val pages = languages.map { language ->
            ReportPage(checked, dictionaries(language), lost, ::embedded).also { page ->
                val finished = page.render()
                ReportCheck.requireFaithful(finished, checked, language)
                val links = ReportCheck.localLinks(finished)
                if (links.isNotEmpty()) throw ReportRejected(language, links.map { "needs another file: $it" })
            }
        }
        val name = if (languages.size == 1) "report.${languages.single().code}.html" else "report.html"
        return path.resolve(name).also { it.writeText(ReportPage.document(pages)) }
    }

    private fun isIntact(file: Attachment): Boolean =
        path.resolve(file.path).let { it.exists() && sha256(it.readBytes()) == file.sha256 }

    private fun embedded(file: Attachment): String? =
        path.resolve(file.path).takeIf { it.exists() }?.let { "data:image/png;base64," + Base64.getEncoder().encodeToString(it.readBytes()) }

    companion object {
        fun sha256(content: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
    }
}

/** A result whose files are gone cannot be a PASS any more. What was proven wrong stays proven; the loss is noted. */
internal fun RunRecord.withoutProofFrom(lost: Set<String>): RunRecord {
    val supported = observations.map { observation -> if (observation.evidence.any { it in lost }) observation.withoutProof() else observation }
    val compared = retestOf?.let { earlier ->
        earlier.copy(cases = earlier.cases.map { case -> supported.firstOrNull(case::isAbout)?.let { case.copy(after = it.verdict) } ?: case })
    }
    return copy(observations = supported, retestOf = compared)
}

private fun Observation.withoutProof(): Observation = when {
    REASON_FILE_MISSING in missing -> this
    verdict == Verdict.PASS ->
        copy(verdict = Verdict.INCONCLUSIVE, reasonCode = REASON_FILE_MISSING, missing = listOf(REASON_FILE_MISSING))
    else -> copy(missing = missing + REASON_FILE_MISSING)
}

/**
 * Takes out what should not travel with a report: real e-mail addresses, tokens and passwords. The same value gets the same
 * replacement everywhere, such as `hidden-1`, so the results stay the same. Pictures are cropped where they are taken.
 */
internal object Privacy {
    private const val HIDDEN = "hidden-"
    private val PRIVATE = listOf(
        // The names that are reserved for examples cannot belong to anybody.
        Regex("(?i)()[a-z0-9._%+-]+@(?!example\\.(?:com|org|net)\\b)(?:[a-z0-9-]+\\.)+[a-z]{2,}"),
        Regex("()eyJ[A-Za-z0-9_-]{8,}(?:\\.[A-Za-z0-9_-]{8,})+"),
        Regex("(?i)(bearer\\s+)(?!$HIDDEN)[a-z0-9._~+/-]{8,}=*"),
        Regex("(?i)(\\\\?\"(?:password|passwd|secret|authorization|cookie)\\\\?\"\\s*:\\s*\\\\?\")(?!$HIDDEN|\")[^\"\\\\]+"),
    )

    /** @return the text without private values, and how many different ones there were. */
    fun hide(text: String): Pair<String, Int> {
        val names = mutableMapOf<String, String>()
        val cleaned = PRIVATE.fold(text) { current, pattern ->
            pattern.replace(current) { found ->
                val kept = found.groupValues[1]
                kept + names.getOrPut(found.value.removePrefix(kept)) { "$HIDDEN${names.size + 1}" }
            }
        }
        return cleaned to names.size
    }
}
