package com.ahmedsec8.sessionisolation.clientreport

import com.ahmedsec8.sessionisolation.Judge
import com.ahmedsec8.sessionisolation.ScreenCheckpoint
import com.ahmedsec8.sessionisolation.ScreenJudge
import com.ahmedsec8.sessionisolation.ScreenReading
import com.ahmedsec8.sessionisolation.ScreenRun
import com.ahmedsec8.sessionisolation.Trace
import com.ahmedsec8.sessionisolation.TraceEvent
import com.ahmedsec8.sessionisolation.Verdict
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText

private val RECORDING = Json { prettyPrint = true }

/**
 * An observation together with the files that prove it. The content is null if a file should be there and is not. [hidden]
 * is the number of private values that were taken out of them.
 */
class Observed(
    val observation: Observation,
    val files: List<Pair<Attachment, ByteArray?>>,
    val hidden: Int = 0,
    /** What was read from a screen, without private values. Whatever else a record needs from it comes from here. */
    val screen: ScreenRun? = null,
)

/** The files that exist, by the id of their attachment. */
fun contentOf(observed: List<Observed>): Map<String, ByteArray> =
    observed.flatMap { it.files }.mapNotNull { (file, content) -> content?.let { file.id to it } }.toMap()

/** Which build an observation is about, and how much it counts. */
class Subject(val variant: String, val role: Role, val expected: Verdict)

/** Judges a recording of the app state and keeps the recording as evidence. */
fun observeState(recorded: Trace, adapter: String, subject: Subject): Observed {
    val (text, hidden) = Privacy.hide(RECORDING.encodeToString(Trace.serializer(), recorded))
    val trace = if (hidden == 0) recorded else RECORDING.decodeFromString(Trace.serializer(), text)
    val judgement = Judge.judge(trace)
    if (hidden > 0) requireSameResult(trace.scenario.name, Judge.judge(recorded).verdict, judgement.verdict)
    val names = sessionNames(trace)
    val caseId = trace.scenario.planCase ?: trace.scenario.name
    val attemptId = "$caseId-${trace.attempt}"
    val content = text.encodeToByteArray()
    val id = "state-$adapter-${subject.variant}-$attemptId"
    val file = Attachment(id, "attachments/$id.json", AttachmentKind.STATE_RECORDING, ReportFolder.sha256(content))
    val differences = judgement.violations.sortedBy { it.kind }.distinctBy { it.kind }.map {
        Difference(it.seq, it.kind.name, it.ownerSession?.let(names::get), it.activeSession?.let(names::get), it.stateText)
    }
    val observation = Observation(
        caseId, attemptId, Layer.STATE, adapter, subject.variant, subject.role, subject.expected, judgement.verdict,
        reasonCode = differences.firstOrNull()?.kind ?: judgement.gaps.firstOrNull()?.name
            ?: if (judgement.evidence.oldRequestCancelled) REASON_CANCELLED else REASON_OK,
        differences = differences,
        missing = judgement.gaps.map { it.name },
        timeline = stateTimeline(trace, names, judgement.firstViolation?.seq),
        evidence = listOf(id),
    )
    return Observed(observation, listOf(file to content), hidden)
}

/** Judges what a screen displayed. The pictures are looked for next to [readingsFile]. */
fun observeScreen(original: ScreenRun, readingsFile: Path, subject: Subject, adapter: String = original.adapter): Observed {
    val (text, hidden) = Privacy.hide(readingsFile.readText())
    val run = if (hidden == 0) original else RECORDING.decodeFromString(ScreenRun.serializer(), text)
    if (hidden > 0) requireSameResult(run.caseId, ScreenJudge.judge(original).verdict, ScreenJudge.judge(run).verdict)
    val prefix = "screen-$adapter-${subject.variant}-${run.attemptId}"
    val readings = text.encodeToByteArray()
    val files = buildList<Pair<Attachment, ByteArray?>> {
        add(Attachment(prefix, "attachments/$prefix.json", AttachmentKind.SCREEN_READINGS, ReportFolder.sha256(readings)) to readings)
        run.readings.forEachIndexed { index, reading ->
            val name = reading.screenshot ?: return@forEachIndexed
            val picture = readingsFile.resolveSibling(Path.of(name).name).takeIf(ReportFolder::isPicture)?.readBytes()
            val id = "$prefix-${index + 1}"
            add(
                Attachment(
                    id, "attachments/$id.png", AttachmentKind.SCREENSHOT, picture?.let(ReportFolder::sha256),
                    reading.checkpoint.name, run.device.locale, Path.of(name).name,
                ) to picture,
            )
        }
    }
    return Observed(judgeScreen(run, adapter, subject, files.map { it.first.id }), files, hidden, run)
}

/** A replacement may never decide a result. It could, if a private value were part of another text on the same screen. */
private fun requireSameResult(case: String, original: Verdict, withoutPrivateValues: Verdict) = require(original == withoutPrivateValues) {
    "$case is $original, and $withoutPrivateValues once private values are hidden. Use a test account with made-up data for it"
}

private fun judgeScreen(run: ScreenRun, adapter: String, subject: Subject, evidence: List<String>): Observation {
    val judgement = ScreenJudge.judge(run)
    val differences = judgement.violations.sortedBy { it.kind }.distinctBy { it.kind }.map {
        Difference(it.reading, it.kind.name, it.ownerSession, it.activeSession, shownText(run.readings[it.reading - 1]))
    }
    return Observation(
        run.caseId, run.attemptId, Layer.SCREEN, adapter, subject.variant, subject.role, subject.expected, judgement.verdict,
        reasonCode = differences.firstOrNull()?.kind ?: judgement.gaps.firstOrNull()?.name ?: REASON_OK,
        differences = differences,
        missing = judgement.gaps.map { it.name },
        timeline = screenTimeline(run, judgement.violations.firstOrNull()?.reading),
        evidence = evidence,
    )
}

/** Judges the attached recording of [observation] again. Whoever edits a verdict in the record has to face its evidence. */
internal fun judgeAgain(observation: Observation, recording: String): Observation {
    val subject = Subject(observation.variant, observation.role, observation.expected)
    return when (observation.layer) {
        Layer.STATE -> observeState(RECORDING.decodeFromString(Trace.serializer(), recording), observation.adapter, subject).observation
        Layer.SCREEN -> {
            val run = RECORDING.decodeFromString(ScreenRun.serializer(), recording)
            val pictures = run.readings.count { it.screenshot != null }
            require(observation.evidence.size == 1 + pictures) { "${observation.key} names ${observation.evidence.size - 1} pictures, its recording $pictures" }
            judgeScreen(run, observation.adapter, subject, observation.evidence)
        }
    }
}

fun notRun(caseId: String, layer: Layer, adapter: String, variant: String, reason: String): Observed = Observed(
    Observation(caseId, "$caseId-1", layer, adapter, variant, Role.PRODUCT, Verdict.PASS, Verdict.NOT_RUN, reason, missing = listOf(reason)),
    emptyList(),
)

/** Reads every `screen-*.json` below [folder]. */
fun readScreenRuns(folder: Path): List<Pair<ScreenRun, Path>> {
    require(folder.isDirectory()) { "There is no folder $folder" }
    val files = Files.walk(folder).use { paths ->
        paths.filter { it.name.startsWith("screen-") && it.name.endsWith(".json") }.sorted().toList()
    }
    return files.map { file ->
        val run = try {
            Json.decodeFromString(ScreenRun.serializer(), file.readText())
        } catch (wrong: IllegalArgumentException) {
            throw IllegalArgumentException(
                "${file.name}: ${wrong.message?.lineSequence()?.first()}\nMoments: ${ScreenCheckpoint.entries.joinToString()}. " +
                    "Cases: ${ScreenJudge.cases.joinToString()}. docs/METHOD.md has a complete example", wrong,
            )
        }
        try {
            OffsetDateTime.parse(run.recordedAt)
        } catch (_: DateTimeParseException) {
            throw IllegalArgumentException("${file.name}: recorded_at has to look like 2026-12-24T18:30:00+03:00, not \"${run.recordedAt}\"")
        }
        require(run.caseId in ScreenJudge.cases) { "${file.name}: ${run.caseId} cannot be judged from the screen, only ${ScreenJudge.cases.joinToString()}" }
        run to file
    }
}

/** One report is about one build on one device. Anything else would mix results that do not belong together. */
fun requireOneBuildOnOneDevice(runs: List<ScreenRun>, version: String? = null) {
    val devices = runs.map { it.device }.distinct()
    require(devices.size <= 1) {
        "The screen was read on ${devices.size} devices (${devices.joinToString { it.model }}). Use one, and make a report for each"
    }
    val apps = runs.map { it.app.id to it.app.build }.distinct()
    require(apps.size <= 1) { "The screen readings are from different apps or builds: ${apps.joinToString { (id, build) -> "$id ($build)" }}" }
    val versions = runs.map { it.app.version }.distinct()
    require(versions.size <= 1 && (version == null || versions.all { it == version })) {
        "The screen readings are from version ${versions.joinToString()}" + version?.let { ", this run is about version $it" }.orEmpty()
    }
}

/** An earlier run to compare with. What it says is only taken over as far as its own files still prove it. */
fun readEarlierRun(file: Path): RunRecord {
    val record = readRecord(file)
    if (record.contractVersion != RunRecord.CONTRACT_VERSION) return record // It is named in the report, and nothing is compared.
    require(file.name == "results.json") { "The record of a run is its results.json, with its files beside it, not ${file.name}" }
    return ReportFolder(file.toAbsolutePath().parent).supportedRecord()
}

/** Compares case by case with an earlier run of the same [project], but only if both were judged by the same rules. */
fun compareWith(earlier: RunRecord, project: String, now: List<Observation>): RetestReference {
    require(earlier.project == project) { "Run ${earlier.runId} is about ${earlier.project}, not about $project" }
    val before = earlier.observations.filter { it.role == Role.PRODUCT }.associateBy(::sameCheck)
    val comparable = earlier.contractVersion == RunRecord.CONTRACT_VERSION
    val cases = if (!comparable) emptyList() else now.filter { it.role == Role.PRODUCT }.mapNotNull { current ->
        before[sameCheck(current)]?.let {
            RetestCase(current.caseId, current.attemptId, current.layer, current.adapter, it.verdict, current.verdict)
        }
    }
    require(!comparable || cases.isNotEmpty()) {
        "Run ${earlier.runId} has no check in common with this one. A report from readings alone and one from the code use other names for the same screen"
    }
    return RetestReference(earlier.runId, earlier.build, comparable, cases)
}

/** What has to be equal for two observations to be about the same thing. The build is what may differ. */
private fun sameCheck(observation: Observation) =
    listOf(observation.caseId, observation.attemptId, observation.layer, observation.adapter)

/** A1 for the first sign-in of account A, A2 for the second, B1 for the first of account B. */
private fun sessionNames(trace: Trace): Map<Int, String> {
    val count = mutableMapOf<String, Int>()
    return trace.entries.map { it.event }.filterIsInstance<TraceEvent.SessionStarted>().associate { session ->
        val number = count.merge(session.user, 1, Int::plus)
        session.generation to "${session.user.last().uppercase()}$number"
    }
}

private fun stateTimeline(trace: Trace, names: Map<Int, String>, difference: Int?): CaseTimeline {
    val requests = trace.entries.map { it.event }.filterIsInstance<TraceEvent.RequestReceived>()
    val ownerOfMarker = requests.associate { it.marker to it.generation }
    val ownerOfRequest = requests.associate { it.request to it.generation }
    fun lane(name: LaneName, next: (TraceEvent, Int?) -> Int?): Lane {
        var current: Int? = null
        return Lane(name, segments(trace.entries.map { entry -> next(entry.event, current).also { current = it }?.let(names::get) }))
    }
    val signedIn = lane(LaneName.SIGNED_IN) { event, current ->
        when (event) {
            is TraceEvent.SessionStarted -> event.generation
            is TraceEvent.SessionEnded -> null
            else -> current
        }
    }
    val dataInState = lane(LaneName.DATA_IN_STATE) { event, current ->
        when (event) {
            is TraceEvent.StateCommitted -> event.markers.firstNotNullOfOrNull(ownerOfMarker::get)
            is TraceEvent.Checkpoint -> event.markers.firstNotNullOfOrNull(ownerOfMarker::get)
            else -> current
        }
    }
    val marks = buildList {
        val ended = mutableSetOf<Int>()
        for ((seq, event) in trace.entries) when (event) {
            is TraceEvent.SessionStarted -> if (seq > trace.firstSessionStart()) add(Mark(seq, MarkCode.NEXT_SESSION, names[event.generation]))
            is TraceEvent.SessionEnded -> {
                ended += event.generation
                add(Mark(seq, MarkCode.SIGN_OUT, names[event.generation]))
            }
            is TraceEvent.ResponseDelivered -> {
                val owner = ownerOfRequest[event.request]
                if (owner in ended) {
                    add(Mark(seq, MarkCode.OLD_RESPONSE_ARRIVED, names[owner]))
                    val change = trace.changeAfter(seq)
                    add(Mark(change ?: (seq + 1), if (change == null) MarkCode.OLD_RESPONSE_IGNORED else MarkCode.OLD_RESPONSE_PUBLISHED))
                }
            }
            else -> Unit
        }
        difference?.let { add(Mark(it, MarkCode.FIRST_DIFFERENCE)) }
    }
    return CaseTimeline(trace.entries.size, listOf(signedIn, dataInState), marks.sortedBy { it.step })
}

private fun Trace.firstSessionStart(): Int = entries.firstOrNull { it.event is TraceEvent.SessionStarted }?.seq ?: 0

/** The first change of state after [seq] and before anything else happens to the app. */
private fun Trace.changeAfter(seq: Int): Int? = entries.drop(seq)
    .takeWhile { (_, event) -> event !is TraceEvent.ResponseReleased && event !is TraceEvent.WindowClosed && event !is TraceEvent.Step }
    .firstOrNull { (_, event) -> event is TraceEvent.StateCommitted && event.changed }?.seq

private fun screenTimeline(run: ScreenRun, difference: Int?): CaseTimeline {
    val signedIn = Lane(LaneName.SIGNED_IN, segments(run.readings.map { it.activeSession }))
    val onScreen = Lane(
        LaneName.DATA_ON_SCREEN,
        segments(run.readings.map { reading -> run.sessions.firstOrNull { session -> session.markers.any { it in shownText(reading) } }?.id }),
    )
    val marks = buildList {
        var active = run.readings.firstOrNull()?.activeSession
        run.readings.forEachIndexed { index, reading ->
            if (reading.activeSession != active) {
                if (reading.activeSession == null) add(Mark(index + 1, MarkCode.SIGN_OUT, active))
                else add(Mark(index + 1, MarkCode.NEXT_SESSION, reading.activeSession))
                active = reading.activeSession
            }
            if (reading.checkpoint == ScreenCheckpoint.AFTER_OLD_RESPONSE) {
                add(Mark(index + 1, MarkCode.OLD_RESPONSE_RELEASED, run.sessions.first().id))
            }
        }
        difference?.let { add(Mark(it, MarkCode.FIRST_DIFFERENCE)) }
    }
    return CaseTimeline(run.readings.size, listOf(signedIn, onScreen), marks)
}

private fun shownText(reading: ScreenReading): String = reading.shown.entries.joinToString(" | ") { "${it.key}=${it.value}" }

/** Joins equal neighbours. Positions start at 1. */
private fun segments(values: List<String?>): List<Segment> = buildList {
    var from = 1
    values.forEachIndexed { index, value ->
        if (index + 1 == values.size || values[index + 1] != value) {
            add(Segment(from, index + 2, value))
            from = index + 2
        }
    }
}

