package com.ahmedsec8.sessionisolation.clientreport

import com.ahmedsec8.sessionisolation.ScreenDevice
import com.ahmedsec8.sessionisolation.Verdict
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi

/**
 * The facts of one run, in no language at all: identifiers, codes and values. Every report is written from this and
 * from nothing else, so two languages cannot disagree about what happened.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RunRecord(
    @SerialName("run_id") val runId: String,
    val project: String,
    val build: Build,
    @SerialName("started_at") val startedAt: String,
    @SerialName("time_zone") val timeZone: String,
    val environment: String,
    val devices: List<ScreenDevice>,
    /** The screen or state holder the planned cases were run on. Results for others are reported separately. */
    @SerialName("main_adapter") val mainAdapter: String,
    val observations: List<Observation>,
    val attachments: List<Attachment>,
    @SerialName("tool_checks") val toolChecks: ToolChecks? = null,
    @SerialName("retest_of") val retestOf: RetestReference? = null,
    val notes: List<Note> = emptyList(),
    /** What to type to repeat the run, without the choice of language. Null if there is nothing to type. */
    @SerialName("repeat_command") val repeatCommand: String? = null,
    /** The rules the verdicts were made under. Runs under different rules are not compared. */
    @SerialName("contract_version") @EncodeDefault val contractVersion: String = CONTRACT_VERSION,
    @SerialName("schema_version") @EncodeDefault val schemaVersion: Int = SCHEMA_VERSION,
) {
    init {
        requireSafeName("run_id", runId)
        val shared = observations.groupBy { it.key }.filterValues { it.size > 1 }.keys
        require(shared.isEmpty()) { "More than one result for ${shared.joinToString()}" }
        require(attachments.distinctBy { it.id }.size == attachments.size) { "Two attachments have the same id" }
        val misplaced = observations.filter { (it.role == Role.COMPARISON) == (it.variant == build.variant) }
        require(misplaced.isEmpty()) { "The comparison has to be another build than ${build.variant}: ${misplaced.joinToString { it.key }}" }
        val unknown = observations.flatMap { it.evidence } - attachments.map { it.id }.toSet()
        require(unknown.isEmpty()) { "Evidence that is not in the list of attachments: ${unknown.joinToString()}" }
    }

    fun toJson(): String = JSON.encodeToString(serializer(), this)

    companion object {
        const val CONTRACT_VERSION = "4"
        const val SCHEMA_VERSION = 1
        private val JSON = Json { prettyPrint = true }

        fun parse(text: String): RunRecord = Json.decodeFromString(serializer(), text).also {
            require(it.schemaVersion == SCHEMA_VERSION) { "This record has format ${it.schemaVersion}. This version reads format $SCHEMA_VERSION" }
        }
    }
}

/** These names become parts of file names, and some come from files that people write by hand. */
internal fun requireSafeName(field: String, name: String) =
    require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))) { "$field \"$name\": use letters, digits, dots, dashes and underscores only" }

/** [revision] is null if the sources were not in a git checkout, and [uncommittedChanges] then is too. */
@Serializable
data class Build(
    val version: String,
    val variant: String,
    val revision: String? = null,
    @SerialName("uncommitted_changes") val uncommittedChanges: Boolean? = null,
)

@Serializable
enum class Layer { STATE, SCREEN }

@Serializable
enum class Role {
    /** The build under test. Only these count. */
    PRODUCT,

    /** A build that is broken on purpose, to show that the test can fail. */
    COMPARISON,

    /** Useful checks beyond the planned cases. */
    ADDITIONAL,
}

@Serializable
data class Observation(
    @SerialName("case_id") val caseId: String,
    @SerialName("attempt_id") val attemptId: String,
    val layer: Layer,
    val adapter: String,
    val variant: String,
    val role: Role,
    val expected: Verdict,
    val verdict: Verdict,
    /** The gravest thing that was proven, else the first piece of evidence that is missing. */
    @SerialName("reason_code") val reasonCode: String,
    /** Everything that was proven wrong: the first occurrence of each kind, the gravest kind first. */
    val differences: List<Difference> = emptyList(),
    /** Codes of evidence that was needed and is not there. Kept even if the verdict is FAIL. */
    val missing: List<String> = emptyList(),
    val timeline: CaseTimeline? = null,
    /** Identifiers in [RunRecord.attachments]. */
    val evidence: List<String> = emptyList(),
) {
    val key: String get() = "$caseId/$attemptId/$layer/$adapter/$variant"

    /** The first in time, whatever its kind. */
    val firstDifference: Difference? get() = differences.minByOrNull { it.step }

    init {
        for ((field, name) in listOf("case_id" to caseId, "attempt_id" to attemptId, "adapter" to adapter, "variant" to variant)) {
            requireSafeName(field, name)
        }
    }
}

/** [step] is the position in the recording of that layer. Sessions are named A1, B1, A2; null means nobody was signed in. */
@Serializable
data class Difference(
    val step: Int,
    val kind: String,
    @SerialName("owner_session") val ownerSession: String?,
    @SerialName("active_session") val activeSession: String?,
    val value: String,
)

@Serializable
data class CaseTimeline(val steps: Int, val lanes: List<Lane>, val marks: List<Mark>)

@Serializable
data class Lane(val name: LaneName, val segments: List<Segment>)

@Serializable
enum class LaneName { SIGNED_IN, DATA_IN_STATE, DATA_ON_SCREEN }

/** [until] is exclusive. */
@Serializable
data class Segment(val from: Int, val until: Int, val session: String?)

@Serializable
data class Mark(val step: Int, val code: MarkCode, val session: String? = null)

@Serializable
enum class MarkCode {
    SIGN_OUT,
    NEXT_SESSION,

    /** The response was let go. On the screen alone nobody can tell whether the app received it. */
    OLD_RESPONSE_RELEASED,
    OLD_RESPONSE_ARRIVED,
    OLD_RESPONSE_IGNORED,
    OLD_RESPONSE_PUBLISHED,
    FIRST_DIFFERENCE,
}

/**
 * [path] is relative to the folder of the record. [uiLocale] is the language of the tested app, not of the report.
 * [sha256] is null if the file was already missing when the record was made.
 */
@Serializable
data class Attachment(
    val id: String,
    val path: String,
    val kind: AttachmentKind,
    val sha256: String?,
    val checkpoint: String? = null,
    @SerialName("ui_locale") val uiLocale: String? = null,
    /** What the file was called where it came from. */
    @SerialName("original_name") val originalName: String? = null,
) {
    val shownName: String get() = originalName ?: path

    init {
        requireSafeName("attachment", id)
        require(path.startsWith("attachments/")) { "$path is not in the folder for attachments" }
        requireSafeName("attachment", path.removePrefix("attachments/"))
    }
}

@Serializable
enum class AttachmentKind { STATE_RECORDING, SCREEN_READINGS, SCREENSHOT }

/** How the evaluator did on cases with a known answer. Reported apart from the findings about the app. */
@Serializable
data class ToolChecks(val total: Int, @SerialName("as_predicted") val asPredicted: Int)

@Serializable
data class RetestReference(
    @SerialName("run_id") val runId: String,
    val build: Build,
    @SerialName("same_contract") val sameContract: Boolean,
    val cases: List<RetestCase>,
)

@Serializable
data class RetestCase(
    @SerialName("case_id") val caseId: String,
    @SerialName("attempt_id") val attemptId: String,
    val layer: Layer,
    val adapter: String,
    val before: Verdict,
    val after: Verdict,
) {
    fun isAbout(observation: Observation): Boolean = observation.role == Role.PRODUCT && caseId == observation.caseId &&
        attemptId == observation.attemptId && layer == observation.layer && adapter == observation.adapter
}

/** Free text. Someone wrote and read both versions; neither is a machine's guess at the other. */
@Serializable
data class Note(val ar: String? = null, val en: String? = null)
