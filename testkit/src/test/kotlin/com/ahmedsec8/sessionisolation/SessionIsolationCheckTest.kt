package com.ahmedsec8.sessionisolation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.hours

/** Misuse and awkward apps: what cannot be judged must not pass, and what is merely unusual must not be blamed. */
class SessionIsolationCheckTest {
    /** A plain app, correct as long as it stays on one thread. Its steps can be overridden one at a time. */
    private open class TextApp(protected val environment: TestEnvironment<String>, render: (String) -> String = { it }) :
        SessionSubject<String> {
        protected val state: MutableStateFlow<String> = environment.stateFlow("", render = render)
        protected var token: String? = null

        override fun signIn(login: SyntheticLogin) {
            token = login.token
            state.value = login.user
        }

        override fun signOut() {
            token = null
            state.value = ""
        }

        override fun requestData() {
            val asking = token ?: return
            environment.scope.launch {
                val payload = load(asking)
                if (token == asking) state.value = payload
            }
        }

        protected open suspend fun load(token: String): String = environment.backend.respond(token)

        override fun exposedState(): String = state.value
    }

    private fun judge(scenario: Scenario = Scenario.AFTER_NEXT_LOAD, factory: SubjectFactory<String>): Judgement =
        Judge.judge(SessionIsolationCheck(factory = factory).run(scenario))

    @Test
    fun `the plain app passes, so the failures below come from the change under test`() =
        assertEquals(Verdict.PASS, judge { TextApp(it) }.verdict)

    @Test
    fun `an adapter that hides response data is inconclusive`() {
        val judgement = judge { TextApp(it, render = { "redacted" }) }
        assertEquals(Verdict.INCONCLUSIVE, judgement.verdict)
        assertTrue(EvidenceGap.BASELINE_NOT_SEEN in judgement.gaps)
    }

    @Test
    fun `an app that throws is inconclusive`() {
        val judgement = judge {
            object : TextApp(it) {
                override fun signOut() = error("sign-out is broken")
            }
        }
        assertEquals(Verdict.INCONCLUSIVE, judgement.verdict)
        assertTrue(EvidenceGap.APP_FAILED in judgement.gaps)
    }

    @Test
    fun `an app that breaks on the second thread is inconclusive`() {
        val main = Thread.currentThread()
        for (scenario in listOf(Scenario.BEFORE_SIGN_OUT_WRITE, Scenario.AFTER_SIGN_OUT_WRITE)) {
            val judgement = judge(scenario) {
                object : TextApp(it) {
                    override fun signOut() {
                        super.signOut()
                        if (Thread.currentThread() !== main) throw NoClassDefFoundError("something the app needs")
                    }
                }
            }
            assertTrue("$scenario: ${judgement.gaps}", EvidenceGap.APP_FAILED in judgement.gaps)
            assertTrue("$scenario", judgement.verdict != Verdict.PASS)
        }
    }

    @Test
    fun `an app that never asks for data is inconclusive`() {
        val judgement = judge {
            object : TextApp(it) {
                override fun requestData() = Unit
            }
        }
        assertEquals(Verdict.INCONCLUSIVE, judgement.verdict)
    }

    @Test
    fun `work that continues on a real thread is inconclusive, not a pass`() {
        val neverDuringTheRun = CountDownLatch(1)
        val judgement = judge {
            object : TextApp(it) {
                override suspend fun load(token: String): String {
                    val payload = super.load(token)
                    if (payload.contains(":r2]")) withContext(Dispatchers.IO) { neverDuringTheRun.await() }
                    return payload
                }
            }
        }
        neverDuringTheRun.countDown()
        assertEquals(listOf(EvidenceGap.WORK_NOT_FINISHED), judgement.gaps)
        assertEquals(Verdict.INCONCLUSIVE, judgement.verdict)
    }

    @Test
    fun `work handed to another coroutine is inconclusive while it runs`() {
        val neverDuringTheRun = CountDownLatch(1)
        val handOvers = listOf<suspend () -> Unit>(
            { delay(1.hours) },
            { withContext(Dispatchers.IO) { neverDuringTheRun.await() } },
        )
        for (work in handOvers) {
            val judgement = judge {
                object : TextApp(it) {
                    override suspend fun load(token: String): String {
                        val payload = super.load(token)
                        if (payload.contains(":r2]")) environment.scope.launch { work() }
                        return payload
                    }
                }
            }
            assertEquals(listOf(EvidenceGap.WORK_NOT_FINISHED), judgement.gaps)
        }
        neverDuringTheRun.countDown()
    }

    @Test
    fun `a request that never got as far as the backend is inconclusive`() {
        val neverDuringTheRun = CountDownLatch(1)
        val judgement = judge {
            object : TextApp(it) {
                override fun requestData() {
                    super.requestData()
                    environment.scope.launch(Dispatchers.IO) { neverDuringTheRun.await() }
                }
            }
        }
        neverDuringTheRun.countDown()
        assertEquals(listOf(EvidenceGap.WORK_NOT_FINISHED), judgement.gaps)
    }

    @Test
    fun `a collector that lives as long as the app or the session does not stand in the way of a pass`() {
        val judgement = judge {
            object : TextApp(it) {
                init {
                    environment.scope.launch { state.collect {} }
                }

                override fun signIn(login: SyntheticLogin) {
                    super.signIn(login)
                    environment.scope.launch { state.collect {} }
                }
            }
        }
        assertEquals(Verdict.PASS, judgement.verdict)
    }

    @Test
    fun `an old token used in a new session is a violation`() {
        val judgement = judge {
            object : TextApp(it) {
                private var firstToken: String? = null
                override suspend fun load(token: String): String =
                    super.load(firstToken ?: token.also { firstToken = token })
            }
        }
        assertEquals(Verdict.FAIL, judgement.verdict)
    }

    @Test
    fun `long-lived work on a real thread is not trusted`() {
        val neverDuringTheRun = CountDownLatch(1)
        val judgement = judge {
            object : TextApp(it) {
                init {
                    environment.scope.launch(Dispatchers.IO) { neverDuringTheRun.await() }
                }
            }
        }
        neverDuringTheRun.countDown()
        assertEquals(listOf(EvidenceGap.WORK_NOT_FINISHED), judgement.gaps)
    }

    @Test
    fun `an old response that changes the state without a recognisable marker is caught`() {
        val unreadCount = judge {
            object : TextApp(it) {
                override suspend fun load(token: String): String {
                    val payload = super.load(token)
                    if (this.token != token) state.value += " (1 new)" // derived from old data, marker gone
                    return payload
                }
            }
        }
        assertEquals(ViolationKind.STATE_DISTURBED, unreadCount.firstViolation?.kind)

        val anonymousError = judge(Scenario.OLD_REQUEST_FAILS) {
            object : TextApp(it) {
                override suspend fun load(token: String): String = try {
                    super.load(token)
                } catch (_: SyntheticFailure) {
                    state.value = "Something went wrong"
                    "never shown"
                }
            }
        }
        assertEquals(Verdict.FAIL, anonymousError.verdict)
    }

    @Test
    fun `a clock on the screen is not blamed on the old response, and does not matter once it is left out`() {
        fun clock(render: (String) -> String) = SubjectFactory<String> {
            object : TextApp(it, render) {
                private var ticks = 0

                init {
                    environment.scope.launch {
                        while (true) {
                            delay(60_000)
                            state.value = state.value.substringBefore(" at ") + " at ${++ticks}"
                        }
                    }
                }
            }
        }
        for (scenario in listOf(Scenario.AFTER_NEXT_LOAD, Scenario.WHILE_SIGNED_OUT, Scenario.NEXT_LOAD_PENDING)) {
            assertEquals(listOf(EvidenceGap.STATE_NOT_QUIET), judge(scenario, clock { it }).gaps)
            assertEquals(Verdict.PASS, judge(scenario, clock { it.substringBefore(" at ") }).verdict)
        }
    }

    @Test
    fun `a clock is no hiding place for text derived from old data`() {
        val judgement = judge {
            object : TextApp(it) {
                init {
                    environment.scope.launch {
                        while (true) {
                            delay(10_000)
                            state.value += "."
                        }
                    }
                }

                override suspend fun load(token: String): String =
                    super.load(token).also { if (this.token != token) state.value += " (1 new)" }
            }
        }
        assertEquals(ViolationKind.STATE_DISTURBED, judgement.firstViolation?.kind)
    }

    @Test
    fun `an app that never shows the next session's answers fails, it is not merely unproven`() {
        val judgement = judge {
            object : TextApp(it) {
                private var sessions = 0
                override fun signIn(login: SyntheticLogin) {
                    sessions++
                    super.signIn(login)
                }

                override fun requestData() {
                    val asking = token ?: return
                    if (sessions == 1) super.requestData() else environment.scope.launch { load(asking) }
                }
            }
        }
        assertEquals(ViolationKind.CURRENT_DATA_REJECTED, judgement.firstViolation?.kind)
    }

    @Test
    fun `ordinary use cannot be confirmed if the adapter does not report loading and errors`() {
        val judgement = judge(Scenario.SINGLE_SESSION) {
            object : TextApp(it) {
                override suspend fun load(token: String): String = try {
                    super.load(token)
                } catch (failure: SyntheticFailure) {
                    failure.marker
                }
            }
        }
        assertEquals(listOf(EvidenceGap.LOADING_NOT_OBSERVED, EvidenceGap.ERROR_NOT_OBSERVED), judgement.gaps)
    }

    @Test
    fun `an app that chains a second request can pass`() {
        val judgement = judge {
            object : TextApp(it) {
                override suspend fun load(token: String): String {
                    super.load(token)
                    return super.load(token)
                }
            }
        }
        assertEquals(Verdict.PASS, judgement.verdict)
    }

    @Test
    fun `an asynchronous sign-out never proves a two-thread scenario, and is not blamed for it`() {
        for (scenario in Scenario.entries.filter { it.needsTwoThreads }) {
            val judgement = Judge.judge(
                SessionIsolationCheck(factory = {
                    object : TextApp(it) {
                        override fun signOut() {
                            environment.scope.launch { super.signOut() }
                        }
                    }
                }).run(scenario),
            )
            assertEquals(scenario.name, Verdict.INCONCLUSIVE, judgement.verdict)
            assertEquals(scenario.name, listOf(EvidenceGap.SWITCH_NOT_EXERCISED), judgement.gaps)
        }
    }

    @Test
    fun `a screen state derived from the recorded one is judged fairly in every scenario`() {
        // This app has no error handling and no loading state, which the last two of these are about.
        for (scenario in Scenario.entries - Scenario.OLD_REQUEST_FAILS - Scenario.SINGLE_SESSION) {
            val judgement = Judge.judge(SessionIsolationCheck(factory = ::DerivedStateApp).run(scenario))
            assertEquals("$scenario ${judgement.violations}", Verdict.PASS, judgement.verdict)
        }
    }

    /** Correct on any thread. The UI reads a flow derived from the state, which follows only when the scheduler runs. */
    private class DerivedStateApp(private val environment: TestEnvironment<String>) : SessionSubject<String> {
        private val state = environment.stateFlow("0") { it }
        private val screen = state.map { it }.stateIn(environment.scope, SharingStarted.Eagerly, state.value)

        @Volatile
        private var token = ""

        private fun nextSession(user: String) = state.update { "${sessionOf(it) + 1} $user" }
        private fun sessionOf(text: String) = text.substringBefore(' ').toInt()

        override fun signIn(login: SyntheticLogin) {
            nextSession(login.user)
            token = login.token
        }

        override fun signOut() = nextSession("")

        override fun requestData() {
            val asking = token
            val session = sessionOf(state.value)
            environment.scope.launch {
                val payload = environment.backend.respond(asking)
                state.update { if (sessionOf(it) == session) "$session $payload" else it }
            }
        }

        override fun exposedState(): String = screen.value
    }

    @Test
    fun `a subject that ignores the recorded flow is rejected up front`() {
        assertThrows(IllegalStateException::class.java) {
            judge {
                object : SessionSubject<String> {
                    override fun signIn(login: SyntheticLogin) = Unit
                    override fun signOut() = Unit
                    override fun requestData() = Unit
                    override fun exposedState() = ""
                }
            }
        }
    }
}
