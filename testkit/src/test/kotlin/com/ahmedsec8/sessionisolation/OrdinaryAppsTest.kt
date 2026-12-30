package com.ahmedsec8.sessionisolation

import com.ahmedsec8.sessionisolation.EvidenceGap.ERROR_NOT_OBSERVED
import com.ahmedsec8.sessionisolation.EvidenceGap.LATE_RESPONSE_NOT_DELIVERED
import com.ahmedsec8.sessionisolation.EvidenceGap.LOADING_NOT_OBSERVED
import com.ahmedsec8.sessionisolation.ViolationKind.CURRENT_DATA_REJECTED
import com.ahmedsec8.sessionisolation.ViolationKind.DATA_AFTER_SIGN_OUT
import com.ahmedsec8.sessionisolation.ViolationKind.ERROR_NOT_CLEARED
import com.ahmedsec8.sessionisolation.ViolationKind.ERROR_NOT_SHOWN
import com.ahmedsec8.sessionisolation.ViolationKind.OLD_ERROR
import com.ahmedsec8.sessionisolation.ViolationKind.OTHER_USERS_DATA
import com.ahmedsec8.sessionisolation.ViolationKind.STATE_DISTURBED
import com.ahmedsec8.sessionisolation.ViolationKind.WRONG_LOADING_STATE
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/** Common ways to write a screen. The correct ones must never fail, and small defects in them must not pass. */
class OrdinaryAppsTest {
    private data class Screen(
        val session: Int = 0,
        val user: String? = null,
        val data: String? = null,
        val loading: Boolean = false,
        val error: String? = null,
        val discarded: Int = 0,
    )

    /** Correct: the session is part of the state and is compared in the same step as the write. */
    private open class App(
        protected val environment: TestEnvironment<Screen>,
        isWaiting: ((Screen) -> Boolean)? = Screen::loading,
        showsError: ((Screen) -> Boolean)? = { it.error != null },
    ) : SessionSubject<Screen> {
        protected val state = environment.stateFlow(Screen(), isWaiting, showsError) { "${it.user} ${it.data} ${it.loading} ${it.error}" }

        @Volatile
        protected var token: String? = null

        override fun signIn(login: SyntheticLogin) {
            state.update { Screen(it.session + 1, login.user) }
            token = login.token
        }

        override fun signOut() {
            token = null
            state.update { Screen(it.session + 1) }
        }

        override fun requestData() {
            val asking = token ?: return
            val session = state.value.session
            state.update { if (it.session == session) started(it) else it }
            environment.scope.launch {
                val answer = runCatching { fetch(asking) }
                state.update { now ->
                    if (now.session != session) discarded(now) else answer.fold({ loaded(now, it) }, { failed(now, "${it.message}") })
                }
            }
        }

        override fun exposedState(): Screen = state.value

        protected open suspend fun fetch(token: String): String = environment.backend.respond(token)
        protected open fun started(now: Screen) = now.copy(loading = true, error = null)
        protected open fun loaded(now: Screen, data: String) = now.copy(data = data, loading = false, error = null)
        protected open fun failed(now: Screen, reason: String) = now.copy(loading = false, error = reason)
        protected open fun discarded(now: Screen) = now
    }

    /** What each scenario leaves open or proves wrong, for those that do not pass. */
    private fun results(
        scenarios: List<Scenario> = Scenario.entries,
        delivery: DeliveryMode = DeliveryMode.SURVIVES_CANCELLATION,
        app: SubjectFactory<Screen>,
    ): Map<Scenario, Set<Enum<*>>> =
        scenarios.associateWith { scenario ->
            (1..scenario.attempts).flatMap { attempt ->
                val judgement = Judge.judge(SessionIsolationCheck(factory = app).run(scenario, delivery, attempt))
                judgement.violations.map { it.kind }.ifEmpty { judgement.gaps }
            }.toSet()
        }.filterValues { it.isNotEmpty() }

    private fun assertPasses(app: SubjectFactory<Screen>) = assertEquals(emptyMap<Scenario, Set<Enum<*>>>(), results(app = app))

    // --- Correct apps ------------------------------------------------------------------------------------------------

    @Test
    fun `the usual screen`() = assertPasses { App(it) }

    @Test
    fun `a spinner only when there is nothing to show`() = assertPasses {
        object : App(it) {
            override fun started(now: Screen) = now.copy(loading = now.data == null, error = null)
        }
    }

    @Test
    fun `signed in without data is the loading screen`() =
        assertPasses { App(it, isWaiting = { now -> now.user != null && now.data == null && now.error == null }) }

    @Test
    fun `an old screen that disappears while the new data loads`() = assertPasses {
        object : App(it) {
            override fun started(now: Screen) = now.copy(data = null, loading = true, error = null)
        }
    }

    @Test
    fun `network and parsing on real background threads`() {
        val apps = listOf<suspend (TestEnvironment<Screen>, suspend () -> String) -> String>(
            { _, fetch -> withContext(Dispatchers.IO) { fetch() } },
            { _, fetch -> fetch().let { data -> withContext(Dispatchers.Default) { Thread.sleep(3); data } } },
            { _, fetch -> withContext(Dispatchers.IO) { fetch() }.also { delay(500) } },
            { _, fetch -> fetch().also { coroutineScope { repeat(20) { async(Dispatchers.Default) { it * it } } } } },
            { environment, fetch -> withContext(environment.backgroundDispatcher) { fetch() } },
        )
        for (inBackground in apps) repeat(REAL_THREAD_ROUNDS) {
            assertPasses {
                object : App(it) {
                    override suspend fun fetch(token: String) = inBackground(environment) { super.fetch(token) }
                }
            }
        }
    }

    @Test
    fun `an error message that goes away by itself`() = assertPasses {
        object : App(it) {
            override fun failed(now: Screen, reason: String): Screen {
                environment.scope.launch { delay(4_000); state.update { shown -> shown.copy(error = null) } }
                return now.copy(loading = false, error = reason)
            }
        }
    }

    @Test
    fun `a field that is not shown to anybody may change`() = assertPasses {
        object : App(it) {
            override fun discarded(now: Screen) = now.copy(discarded = now.discarded + 1)
        }
    }

    @Test
    fun `several requests for one screen`() {
        assertPasses {
            object : App(it) {
                override suspend fun fetch(token: String) = super.fetch(token) + " and ${super.fetch(token).length} more"
            }
        }
        assertPasses {
            object : App(it) {
                override suspend fun fetch(token: String) = coroutineScope {
                    listOf(async { super.fetch(token) }, async { super.fetch(token) }).map { part -> part.await() }.joinToString()
                }
            }
        }
    }

    @Test
    fun `automatic retries, soon or after a long pause`() {
        for (pause in listOf(1_000L, 45_000L)) assertPasses {
            object : App(it) {
                override suspend fun fetch(token: String): String {
                    repeat(3) { runCatching { super.fetch(token) }.onSuccess { data -> return data }; delay(pause) }
                    return super.fetch(token)
                }
            }
        }
    }

    @Test
    fun `one request at a time, a debounce and a minimum time for the spinner`() = assertPasses {
        object : App(it) {
            private var running: Pair<Int, Job>? = null

            override fun requestData() {
                val session = state.value.session
                if (running?.first == session && running?.second?.isActive == true) return
                val before = environment.scope.coroutineContext[Job]!!.children.toSet()
                super.requestData()
                running = (environment.scope.coroutineContext[Job]!!.children.toSet() - before).firstOrNull()?.let { job -> session to job }
            }

            override suspend fun fetch(token: String): String {
                delay(300)
                return super.fetch(token).also { delay(500) }
            }
        }
    }

    // --- Correct apps that do not show everything in this state --------------------------------------------------------

    @Test
    fun `errors shown somewhere else are left open, not blamed`() {
        val results = results {
            object : App(it, showsError = null) {
                override fun failed(now: Screen, reason: String) = now.copy(loading = false) // and a snackbar
            }
        }
        assertEquals(mapOf(Scenario.SINGLE_SESSION to setOf(ERROR_NOT_OBSERVED)), results)
    }

    @Test
    fun `a screen that never says it is loading is left open`() {
        val results = results {
            object : App(it) {
                override fun started(now: Screen) = now.copy(error = null)
            }
        }
        assertEquals(mapOf(Scenario.SINGLE_SESSION to setOf(LOADING_NOT_OBSERVED)), results)
    }

    @Test
    fun `a request that only timed out does not count as cancelled`() {
        val app = SubjectFactory<Screen> {
            object : App(it) {
                override suspend fun fetch(token: String) = withTimeout(20_000) { super.fetch(token) }
                override fun failed(now: Screen, reason: String) = now
            }
        }
        val judgement = Judge.judge(SessionIsolationCheck(factory = app).run(Scenario.AFTER_NEXT_LOAD, DeliveryMode.HONOURS_CANCELLATION))
        assertEquals(true, LATE_RESPONSE_NOT_DELIVERED in judgement.gaps)
    }

    @Test
    fun `a request that timed out before the old response came is no test of the guard`() {
        // No guard at all, but the request gives up after a minute, and more virtual time than that goes by in the scenario.
        val app = SubjectFactory<Screen> {
            object : App(it) {
                override suspend fun fetch(token: String) = withTimeout(60_000) { super.fetch(token) }
                override fun discarded(now: Screen) = now.copy(data = "of whoever asked")
                override fun failed(now: Screen, reason: String) = now
            }
        }
        val hurried = Judge.judge(SessionIsolationCheck(settleBudget = 30.seconds, app).run(Scenario.AFTER_NEXT_LOAD))
        assertEquals(true, LATE_RESPONSE_NOT_DELIVERED in hurried.gaps)
        val patient = Judge.judge(SessionIsolationCheck(settleBudget = 5.seconds, app).run(Scenario.AFTER_NEXT_LOAD))
        assertEquals("a smaller settleBudget is the way out", Verdict.FAIL, patient.verdict)
    }

    @Test
    fun `timers of the app are never mistaken for the old response`() {
        val idleSignOut = SubjectFactory<Screen> {
            object : App(it) {
                private var timer: Job? = null

                override fun requestData() {
                    timer?.cancel()
                    timer = environment.scope.launch { delay(300_000); signOut() }
                    super.requestData()
                }
            }
        }
        val question = SubjectFactory<Screen> {
            object : App(it) {
                private var timer: Job? = null

                override fun requestData() {
                    timer?.cancel()
                    timer = environment.scope.launch { delay(120_000); state.update { now -> now.copy(user = "${now.user}, still there?") } }
                    super.requestData()
                }
            }
        }
        val impatient = SubjectFactory<Screen> {
            object : App(it) {
                override suspend fun fetch(token: String): String {
                    val answer = environment.scope.async { super.fetch(token) }
                    return withTimeoutOrNull(75_000) { answer.await() } ?: throw IOException("timeout")
                }
            }
        }
        for (app in listOf(idleSignOut, question, impatient)) {
            assertEquals(emptyList<Enum<*>>(), results(app = app).values.flatten().filter { it is ViolationKind })
        }
    }

    /** The app makes its state itself, out of two flows, and the adapter copies what it shows. Written twice, with and without the guard. */
    private class OwnState(environment: TestEnvironment<Screen>, private val guarded: Boolean) : SessionSubject<Screen> {
        private val api = environment.backend
        private val scope = environment.scope
        private val user = MutableStateFlow<String?>(null)
        private val load = MutableStateFlow(Screen())
        private val shown = environment.stateFlow(Screen(), Screen::loading, { it.error != null }) { "${it.user} ${it.data} ${it.loading} ${it.error}" }
        private val state = combine(user, load) { user, load -> load.copy(user = user) }
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000), Screen())
        private var token: String? = null

        init {
            scope.launch { state.collect { shown.value = it } }
        }

        override fun signIn(login: SyntheticLogin) {
            token = login.token
            user.value = login.user
            load.value = Screen()
        }

        override fun signOut() {
            token = null
            user.value = null
            load.value = Screen()
        }

        override fun requestData() {
            val asking = token ?: return
            fun change(block: (Screen) -> Screen) = load.update { if (!guarded || token == asking) block(it) else it }
            change { it.copy(loading = true, error = null) }
            scope.launch {
                val answer = runCatching { api.respond(asking) }
                change { now -> answer.fold({ now.copy(data = it, loading = false) }, { now.copy(loading = false, error = it.message) }) }
            }
        }

        override fun exposedState(): Screen = state.value
    }

    @Test
    fun `a state that the app makes itself, copied by the adapter`() {
        val oneThread = Scenario.entries.filterNot { it.needsTwoThreads }
        assertEquals(emptyMap<Scenario, Set<Enum<*>>>(), results(oneThread) { OwnState(it, guarded = true) })
        val nothingToFind = setOf(Scenario.UPDATE_BEFORE_SIGN_OUT, Scenario.SINGLE_SESSION, Scenario.DURING_PROCESSING)
        assertEquals(oneThread.toSet() - nothingToFind, results(oneThread) { OwnState(it, guarded = false) }.keys)
    }

    // --- Defects -----------------------------------------------------------------------------------------------------

    /** The next three are what a stranger wrote when asked to fool this tool, and did. */
    @Test
    fun `an old answer kept for a time without network`() {
        fun app(remembersWhose: Boolean) = SubjectFactory<Screen> {
            object : App(it) {
                private var kept: Pair<String, String>? = null

                override fun signOut() {
                    kept = null
                    super.signOut()
                }

                override suspend fun fetch(token: String) = super.fetch(token).also { data -> kept = token to data }
                override fun failed(now: Screen, reason: String): Screen {
                    val fallback = kept?.takeIf { (owner, _) -> !remembersWhose || owner == token }?.second
                    return super.failed(now, reason).copy(data = fallback ?: now.data)
                }
            }
        }
        assertPasses(app(remembersWhose = true))
        assertEquals(setOf(OTHER_USERS_DATA), results(app = app(remembersWhose = false))[Scenario.AFTER_NEXT_LOAD])
    }

    @Test
    fun `an old error that shows only after a retry`() {
        val results = results {
            object : App(it) {
                override suspend fun fetch(token: String): String = try {
                    super.fetch(token)
                } catch (_: IOException) {
                    delay(1_000)
                    super.fetch(token)
                }

                override fun discarded(now: Screen) = now // the data is guarded

                override fun requestData() {
                    val asking = token ?: return
                    val session = state.value.session
                    state.update { now -> started(now) }
                    environment.scope.launch {
                        try {
                            val data = fetch(asking)
                            state.update { now -> if (now.session == session) loaded(now, data) else now }
                        } catch (failure: IOException) {
                            state.update { now -> failed(now, "${failure.message}") } // the error is not
                        }
                    }
                }
            }
        }
        assertEquals(setOf(OLD_ERROR), results[Scenario.OLD_REQUEST_FAILS])
    }

    @Test
    fun `a check that is out of date when the parsing is done`() {
        val parsers = listOf<suspend (TestEnvironment<Screen>) -> Unit>(
            { delay(500) },
            { withContext(it.backgroundDispatcher) {} },
            { withContext(Dispatchers.Default) { Thread.sleep(2) } },
        )
        val fetchers = listOf<(TestEnvironment<Screen>) -> CoroutineDispatcher>({ it.dispatcher }, { it.backgroundDispatcher }, { Dispatchers.IO })
        for ((p, parse) in parsers.withIndex()) for ((f, fetcher) in fetchers.withIndex()) {
            val caught = List(REAL_THREAD_ROUNDS) {
                results(listOf(Scenario.DURING_PROCESSING)) {
                    object : App(it) {
                        override fun requestData() {
                            val asking = token ?: return
                            val session = state.value.session
                            state.update { now -> started(now) }
                            environment.scope.launch {
                                val answer = runCatching { withContext(fetcher(environment)) { fetch(asking) } }
                                if (state.value.session != session) return@launch
                                parse(environment)
                                state.update { now -> answer.fold({ data -> loaded(now, data) }, { failure -> failed(now, "${failure.message}") }) }
                            }
                        }
                    }
                }.values.flatten().any { kind -> kind is ViolationKind }
            }
            // On a real dispatcher the work can be over before the coroutine is even suspended. Injected ones are exact.
            val exact = p < 2 && f < 2
            if (exact) assertEquals(true, caught.all { it }) else assertEquals(true, caught.any { it })
        }
    }

    @Test
    fun `an error that nobody is told about`() {
        val results = results {
            object : App(it) {
                override fun failed(now: Screen, reason: String) = now.copy(loading = false, data = null)
            }
        }
        assertEquals(mapOf(Scenario.SINGLE_SESSION to setOf(ERROR_NOT_SHOWN)), results)
    }

    @Test
    fun `an error message that stays after the retry has worked`() {
        val results = results {
            object : App(it) {
                override fun started(now: Screen) = now.copy(loading = true)
                override fun loaded(now: Screen, data: String) = now.copy(data = data, loading = false)
                override fun failed(now: Screen, reason: String) = now.copy(loading = false, error = "Something went wrong")
            }
        }
        assertEquals(mapOf(Scenario.SINGLE_SESSION to setOf(ERROR_NOT_CLEARED)), results)
    }

    @Test
    fun `a spinner that never stops after an error`() {
        val results = results {
            object : App(it) {
                override fun failed(now: Screen, reason: String) = now.copy(error = reason)
            }
        }
        assertEquals(mapOf(Scenario.SINGLE_SESSION to setOf(WRONG_LOADING_STATE)), results)
    }

    @Test
    fun `an old response that uses up the next user's wait`() {
        val results = results {
            object : App(it) {
                @Volatile
                private var expecting = false

                override fun requestData() {
                    expecting = true
                    super.requestData()
                }

                override fun loaded(now: Screen, data: String): Screen =
                    if (expecting) super.loaded(now, data).also { expecting = false } else now.copy(loading = false)

                override fun discarded(now: Screen) = now.also { expecting = false }
            }
        }
        assertEquals(setOf(CURRENT_DATA_REJECTED), results[Scenario.NEXT_LOAD_PENDING])
    }

    @Test
    fun `a leak is called a leak, whatever else the old response does first`() {
        val trace = SessionIsolationCheck { environment ->
            object : App(environment) {
                override fun requestData() {
                    val asking = token ?: return
                    state.update { it.copy(loading = true) }
                    environment.scope.launch {
                        val data = fetch(asking)
                        state.update { it.copy(loading = false) }
                        state.update { it.copy(data = data) }
                    }
                }
            }
        }.run(Scenario.NEXT_LOAD_PENDING)
        assertEquals(OTHER_USERS_DATA, Judge.judge(trace).gravestViolation?.kind)
    }

    /**
     * The usual shape of a newer app: a refresh is an event in a flow, the request is made inside of a collector that never
     * ends, and `stateIn` keeps the result. All of it runs in a scope of the app's own.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private class Flows(private val environment: TestEnvironment<Screen>, private val latestOnly: Boolean) : SessionSubject<Screen> {
        private data class Ask(val user: String?, val token: String?, val number: Int)

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also(environment::follow)
        private val asks = MutableStateFlow(Ask(null, null, 0))
        private fun answerTo(ask: Ask) = flow {
            val empty = Screen(user = ask.user)
            if (ask.token == null || ask.number == 0) return@flow emit(empty)
            emit(empty.copy(loading = true))
            emit(
                try {
                    empty.copy(data = environment.backend.respond(ask.token))
                } catch (failure: IOException) {
                    empty.copy(error = failure.message)
                },
            )
        }

        val state = (if (latestOnly) asks.flatMapLatest(::answerTo) else asks.flatMapMerge(transform = ::answerTo))
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000), Screen())
        private val shown = environment.stateFlow(Screen(), Screen::loading, { it.error != null }) { "${it.user} ${it.data} ${it.error}" }

        init {
            environment.scope.launch { state.collect { shown.value = it } }
        }

        override fun signIn(login: SyntheticLogin) {
            asks.value = Ask(login.user, login.token, 0)
        }

        override fun signOut() {
            asks.value = Ask(null, null, 0)
        }

        override fun requestData() = asks.update { it.copy(number = it.number + 1) }
        override fun exposedState(): Screen = state.value
    }

    @Test
    fun `requests inside a collector that never ends`() {
        val oneThread = Scenario.entries.filterNot { it.needsTwoThreads }
        fun with(delivery: DeliveryMode, latestOnly: Boolean) = results(oneThread, delivery) { Flows(it, latestOnly) }
        assertEquals("Retrofit and Ktor", emptyMap<Scenario, Set<Enum<*>>>(), with(DeliveryMode.HONOURS_CANCELLATION, latestOnly = true))
        // flatMapLatest waits for the old request, so with a client that does not let go the old data stays on the screen.
        assertEquals(setOf<Enum<*>>(DATA_AFTER_SIGN_OUT, STATE_DISTURBED), with(DeliveryMode.SURVIVES_CANCELLATION, latestOnly = true)[Scenario.WHILE_SIGNED_OUT])
        for (delivery in DeliveryMode.entries) {
            val leaking = with(delivery, latestOnly = false)
            assertTrue(leaking.toString(), OTHER_USERS_DATA in leaking.getValue(Scenario.AFTER_NEXT_LOAD))
        }
    }

    /** Collectors that a screen starts for itself, and that the next user's screen starts again. */
    @Test
    fun `a new model with collectors of its own for every session`() =
        assertEquals(emptyMap<Scenario, Set<Enum<*>>>(), results(Scenario.entries.filterNot { it.needsTwoThreads }, app = ::NewModelEachTime))

    @OptIn(ExperimentalCoroutinesApi::class)
    private class NewModelEachTime(private val environment: TestEnvironment<Screen>) : SessionSubject<Screen> {
        private class Model(user: String, val token: String, val scope: CoroutineScope) {
            val state = MutableStateFlow(Screen(user = user))

            init {
                state.map { it.data?.length }.shareIn(scope, SharingStarted.Lazily, 1)
                scope.launch { state.map { it.loading }.collectLatest { delay(100) } }
            }
        }

        private val shown = environment.stateFlow(Screen(), Screen::loading, { it.error != null }) { "${it.user} ${it.data} ${it.error}" }
        private var model: Model? = null
        private var screen: Job? = null

        override fun signIn(login: SyntheticLogin) {
            val opened = Model(login.user, login.token, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also(environment::follow))
            screen = environment.scope.launch { opened.state.collect { shown.value = it } }
            model = opened
        }

        override fun signOut() {
            screen?.cancel()
            model?.scope?.cancel()
            model = null
            shown.value = Screen()
        }

        override fun requestData() {
            val asking = model ?: return
            asking.state.update { it.copy(loading = true, error = null) }
            asking.scope.launch {
                try {
                    val data = environment.backend.respond(asking.token)
                    asking.state.update { it.copy(data = data, loading = false) }
                } catch (failure: IOException) {
                    asking.state.update { it.copy(loading = false, error = failure.message) }
                }
            }
        }

        override fun exposedState(): Screen = model?.state?.value ?: Screen()
    }

    private companion object {
        const val REAL_THREAD_ROUNDS = 5
    }
}
