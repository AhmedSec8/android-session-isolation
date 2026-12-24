package com.ahmedsec8.sessionisolation.report

import com.ahmedsec8.sessionisolation.Judge
import com.ahmedsec8.sessionisolation.Judgement
import com.ahmedsec8.sessionisolation.Trace
import com.ahmedsec8.sessionisolation.Verdict
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/** A finished set of checks. Names are attached here, after [Judge] has already decided. */
@Serializable
public data class IsolationReport(
    val source: SourceInfo,
    val runtime: String,
    val checks: List<CheckResult>,
    val uiEvidence: List<UiEvidence>,
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault val schemaVersion: Int = 2,
) {
    val allAsExpected: Boolean
        get() = checks.all { it.asExpected } && uiEvidence.none { it.status == UiStatus.FAILED }

    public fun toJson(): String = PRETTY_JSON.encodeToString(serializer(), this)

    public fun toHtml(): String = HtmlReport(this).render()
}

private val PRETTY_JSON = Json { prettyPrint = true }

/** [revision] is null when the sources are not in a git checkout. */
@Serializable
public data class SourceInfo(val revision: String?, val uncommittedChanges: Boolean?)

@Serializable
public enum class SubjectRole(public val title: String) {
    BEFORE_FIX("Before the fix"),
    AFTER_FIX("After the fix"),
    CONTROL("Control"),
}

@Serializable
public data class SubjectInfo(val name: String, val role: SubjectRole, val summary: String)

@Serializable
public data class CheckResult(
    val subject: SubjectInfo,
    val expected: Verdict,
    val judgement: Judgement,
    val traceSha256: String,
    val trace: Trace,
) {
    val asExpected: Boolean get() = judgement.verdict == expected

    public companion object {
        /** Judges [trace] on its own, then labels the outcome with [subject] and the verdict predicted for it. */
        public fun of(subject: SubjectInfo, expected: Verdict, trace: Trace): CheckResult =
            CheckResult(subject, expected, Judge.judge(trace), sha256(trace), trace)

        private fun sha256(trace: Trace): String =
            MessageDigest.getInstance("SHA-256")
                .digest(Json.encodeToString(Trace.serializer(), trace).encodeToByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}

@Serializable
public enum class UiStatus { PASSED, FAILED, NOT_RUN }

/** What a UI test confirmed on a rendered screen. Never merged into a [Judgement]. */
@Serializable
public data class UiEvidence(
    val environment: String,
    val status: UiStatus,
    val tests: List<UiTest>,
    val note: String,
)

@Serializable
public data class UiTest(val name: String, val status: UiStatus)
