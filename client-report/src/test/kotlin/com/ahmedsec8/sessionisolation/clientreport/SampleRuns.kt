package com.ahmedsec8.sessionisolation.clientreport

import com.ahmedsec8.sessionisolation.DeliveryMode
import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.ScreenApp
import com.ahmedsec8.sessionisolation.ScreenCheckpoint
import com.ahmedsec8.sessionisolation.ScreenDevice
import com.ahmedsec8.sessionisolation.ScreenReading
import com.ahmedsec8.sessionisolation.ScreenRun
import com.ahmedsec8.sessionisolation.ScreenSession
import com.ahmedsec8.sessionisolation.SessionIsolationCheck
import com.ahmedsec8.sessionisolation.SessionSubject
import com.ahmedsec8.sessionisolation.SyntheticFailure
import com.ahmedsec8.sessionisolation.SyntheticLogin
import com.ahmedsec8.sessionisolation.TestEnvironment
import com.ahmedsec8.sessionisolation.Verdict
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/** A small real app, so that the tests of the report work with recordings that are what they claim to be. */
internal enum class SampleApp {
    CORRECT,

    /** Shows whatever arrives. */
    UNGUARDED,

    /** Never asks either, but cancels its requests at sign-out. */
    CANCELS,

    /** Same as UNGUARDED, but the spinner stops one write before the leak, and only while somebody is waiting. */
    LEAKS_WHILE_WAITING,

    /** Compares accounts instead of sessions. */
    USER_ID_ONLY,

    /** Checks first and writes afterwards. Fails only if the session changes in between. */
    CHECKS_THEN_WRITES,

    /** Never shows whose old data arrived, but counts it. */
    COUNTS_OLD_ANSWERS,

    /** Keeps the error after a successful retry. */
    KEEPS_ERRORS,

    /** Compares sessions for data, but shows every error. */
    UNGUARDED_ERRORS,
}

private data class SampleState(
    val session: Int = 0,
    val user: String? = null,
    val data: String? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val news: Int = 0,
)

private class SampleSubject(private val app: SampleApp, private val environment: TestEnvironment<SampleState>) : SessionSubject<SampleState> {
    private val state = environment.stateFlow(SampleState(), SampleState::loading, { it.error != null }) {
        "user=${it.user} data=${it.data} loading=${it.loading} error=${it.error} news=${it.news}"
    }

    @Volatile
    private var token: String? = null
    private val requests = mutableListOf<Job>()

    override fun signIn(login: SyntheticLogin) {
        state.update { SampleState(it.session + 1, login.user) }
        token = login.token
    }

    override fun signOut() {
        token = null
        if (app == SampleApp.CANCELS) requests.forEach { it.cancel() }
        state.update { SampleState(it.session + 1) }
    }

    override fun requestData() {
        val asking = token ?: return
        state.update { it.copy(loading = true, error = if (app == SampleApp.KEEPS_ERRORS) it.error else null) }
        val asked = state.value
        requests += environment.scope.launch {
            try {
                show(asked, environment.backend.respond(asking))
            } catch (failure: SyntheticFailure) {
                state.update { if (it.session == asked.session || app == SampleApp.UNGUARDED_ERRORS) it.copy(loading = false, error = failure.marker) else it }
            }
        }
    }

    private fun show(asked: SampleState, data: String) {
        fun SampleState.showing() = copy(data = data, loading = false)
        fun guarded(other: (SampleState) -> SampleState = { it }) =
            state.update { if (it.session == asked.session) it.showing() else other(it) }
        when (app) {
            SampleApp.CORRECT, SampleApp.KEEPS_ERRORS, SampleApp.UNGUARDED_ERRORS -> guarded()
            SampleApp.UNGUARDED, SampleApp.CANCELS -> state.update { it.showing() }
            SampleApp.USER_ID_ONLY -> state.update { if (it.user == asked.user) it.showing() else it }
            SampleApp.COUNTS_OLD_ANSWERS -> guarded { it.copy(news = it.news + 1) }
            SampleApp.CHECKS_THEN_WRITES -> {
                val now = state.value
                if (now.session == asked.session) state.value = now.showing()
            }
            SampleApp.LEAKS_WHILE_WAITING -> if (state.value.session != asked.session && state.value.loading) {
                state.update { it.copy(loading = false) }
                state.update { it.copy(data = data) }
            } else {
                guarded()
            }
        }
    }

    override fun exposedState(): SampleState = state.value
}

/** What a project of its own would pass to [writeClientReport]. */
internal fun reportOn(app: SampleApp, output: Path, language: String, retestOf: Path? = null, screenReadings: Path? = null): Path =
    writeClientReport("Shop", "1", language, output, severalThreads = true, screenReadings, retestOf) { SampleSubject(app, it) }

internal fun reportOnCancelling(output: Path): Path =
    writeClientReport("Shop", "1", "both", output, delivery = DeliveryMode.HONOURS_CANCELLATION) { SampleSubject(SampleApp.CANCELS, it) }

internal const val CARD = "profile-card"
internal val DEVICE = ScreenDevice("maker", "model", "15", 35, emulator = false, locale = "en-US")

/** Every scenario on [app], judged and with its recordings. */
internal fun stateResults(app: SampleApp, adapter: String = CARD): List<Observed> = Scenario.entries.flatMap { scenario ->
    (1..scenario.attempts).map { attempt ->
        observeState(
            SessionIsolationCheck(factory = { SampleSubject(app, it) }).run(scenario, attempt = attempt),
            adapter, Subject("fixed", if (scenario.planCase != null) Role.PRODUCT else Role.ADDITIONAL, Verdict.PASS),
        )
    }
}

/** Enough for a file to be taken for a picture. What follows is different for every one. */
internal val PNG_START = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

/** What a tester could have written down, with a picture of every moment. In [leaking] cases the old data comes back at the end. */
internal fun screenResults(folder: Path, leaking: Set<String> = emptySet(), change: (ScreenRun) -> ScreenRun = { it }): List<Observed> {
    val a = ScreenSession("A1", "User A", listOf("note A1"))
    val b = ScreenSession("B1", "User B", listOf("note B1"))
    val next = listOf(ScreenCheckpoint.NEXT_USER_WAITING, ScreenCheckpoint.AFTER_OLD_RESPONSE, ScreenCheckpoint.NEXT_USER_SHOWN)
    folder.createDirectories()
    return PLANNED_SCREEN_CASES.map { caseId ->
        fun reading(checkpoint: ScreenCheckpoint, session: ScreenSession?, note: String) =
            ScreenReading(checkpoint, session?.id, mapOf("user" to (session?.user ?: "Nobody"), "note" to note), "$caseId-$checkpoint.png")
        val old = if (caseId in leaking) "note A1" else null
        val readings = listOf(
            reading(ScreenCheckpoint.BEFORE_SIGN_OUT, a, "note A1"), reading(ScreenCheckpoint.AFTER_SIGN_OUT, null, "nothing"),
        ) + when (caseId) {
            "A01" -> listOf(reading(ScreenCheckpoint.NEXT_USER_SHOWN, b, "note B1"), reading(ScreenCheckpoint.AFTER_OLD_RESPONSE, b, old ?: "note B1"))
            "A03" -> listOf(reading(ScreenCheckpoint.AFTER_OLD_RESPONSE, null, old ?: "nothing"))
            else -> next.map { reading(it, b, if (it == ScreenCheckpoint.NEXT_USER_SHOWN) "note B1" else old?.takeIf { _ -> it == next[1] } ?: "loading") }
        }
        val run = change(
            ScreenRun(caseId, "$caseId-1", CARD, "fixed", ScreenApp("app", "1", "debug"), DEVICE, "2026-01-02T03:04:05+03:00", listOf(a, b), readings, true),
        )
        run.readings.mapNotNull { it.screenshot }.forEach { folder.resolve(it).writeBytes(PNG_START + it.encodeToByteArray()) }
        val file = folder.resolve("screen-$caseId.json")
        file.writeText(Json.encodeToString(ScreenRun.serializer(), run))
        observeScreen(run, file, Subject(run.variant, Role.PRODUCT, Verdict.PASS))
    }
}

internal fun unreadScreens(): List<Observed> = PLANNED_SCREEN_CASES.map { notRun(it, Layer.SCREEN, CARD, "fixed", REASON_NO_DEVICE) }

internal fun recordOf(results: List<Observed>): RunRecord = RunRecord(
    "run-1", "demo", Build("1", "fixed"), "2026-01-02T03:04:05+03:00", "Asia/Aden", "Java", listOf(DEVICE), CARD,
    results.map { it.observation }, results.flatMap { it.files }.map { it.first }, repeatCommand = "./gradlew clientReport",
)
