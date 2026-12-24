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
 * One run on disk: `results.json`, its attachments, and a report for each language the client chose.
 *
 * The record is written first and never depends on a report. If a text is missing or a page contradicts the record, the
 * results stay and no page is written at all.
 */
class ReportFolder(val path: Path) {
    val recordFile: Path get() = path.resolve("results.json")

    /** @param attachments the content by id. What is missing here is recorded as missing. */
    fun writeRecord(record: RunRecord, attachments: Map<String, ByteArray>) {
        record.attachments.forEach { file -> attachments[file.id]?.let { SecretScan.requireClean(file, it) } }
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

    /** @return the files written, one for each of [languages]. */
    fun writeReports(
        languages: List<Language>,
        dictionaries: (Language) -> Dictionary = Dictionary::load,
    ): List<Path> {
        val checked = supportedRecord()
        val lost = lostFiles(checked)
        val pages = languages.associateWith { language ->
            val other = (languages - language).firstOrNull()
            val page = ReportPage(checked, dictionaries(language), lost, other, ::embedded).render()
            ReportCheck.requireFaithful(page, checked, language)
            val known = languages.map { it.fileName }
            val broken = ReportCheck.localLinks(page).filter { it !in known && !path.resolve(it).exists() }
            if (broken.isNotEmpty()) throw ReportRejected(language, broken.map { "broken link: $it" })
            page
        }
        return pages.map { (language, page) -> path.resolve(language.fileName).also { it.writeText(page) } }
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

/** The last look before files leave the machine. Test data is invented, so anything that looks real does not belong here. */
internal object SecretScan {
    private val PATTERNS = mapOf(
        "a bearer token" to Regex("(?i)bearer\\s+[a-z0-9._~+/-]{8,}"),
        "a JSON web token" to Regex("eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"),
        // The names that are reserved for examples cannot belong to anybody.
        "an e-mail address" to Regex("(?i)[a-z0-9._%+-]+@(?!example\\.(com|org|net)\\b)([a-z0-9-]+\\.)+[a-z]{2,}"),
        "a password field" to Regex("(?i)\"(password|passwd|secret|authorization|cookie)\"\\s*:"),
    )

    fun requireClean(file: Attachment, content: ByteArray) {
        if (file.kind == AttachmentKind.SCREENSHOT) return // Pictures are cropped where they are taken.
        val text = content.decodeToString()
        val found = PATTERNS.filterValues { it.containsMatchIn(text) }.keys
        require(found.isEmpty()) { 
            "${file.path} contains ${found.joinToString()}, so no report is written. Use invented accounts, for example someone@example.com"
        }
    }
}
