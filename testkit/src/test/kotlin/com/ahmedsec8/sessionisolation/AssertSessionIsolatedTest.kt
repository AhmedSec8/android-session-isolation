package com.ahmedsec8.sessionisolation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AssertSessionIsolatedTest {
    private data class Inbox(val session: Int = 0, val user: String? = null, val message: String? = null, val loading: Boolean = false, val error: String? = null)

    private class InboxSubject(
        private val environment: TestEnvironment<Inbox>,
        private val guarded: Boolean,
        tellsLoading: Boolean = true,
        private val scope: CoroutineScope = environment.scope,
    ) : SessionSubject<Inbox> {
        private val inbox: MutableStateFlow<Inbox> =
            environment.stateFlow(Inbox(), Inbox::loading.takeIf { tellsLoading }, { it.error != null }) { "${it.user} ${it.message} ${it.error}" }
        private var token = ""

        override fun signIn(login: SyntheticLogin) {
            token = login.token
            inbox.update { Inbox(it.session + 1, login.user) }
        }

        override fun signOut() = inbox.update { Inbox(it.session + 1) }

        override fun requestData() {
            val session = inbox.value.session
            fun change(block: (Inbox) -> Inbox) = inbox.update { if (!guarded || it.session == session) block(it) else it }
            change { it.copy(loading = true, error = null) }
            scope.launch {
                try {
                    val message = environment.backend.respond(token)
                    change { it.copy(message = message, loading = false) }
                } catch (failure: IOException) {
                    change { it.copy(loading = false, error = failure.message) }
                }
            }
        }

        override fun exposedState() = inbox.value
    }

    @Test
    fun `an isolated app passes, with or without a second thread`() {
        assertSessionIsolated { InboxSubject(it, guarded = true) }
        assertSessionIsolated(severalThreads = true) { InboxSubject(it, guarded = true) }
    }

    @Test
    fun `a leak fails the test and says where and what`() {
        val failure = assertThrows(AssertionError::class.java) { assertSessionIsolated { InboxSubject(it, guarded = false) } }
        val lines = failure.message!!.lines()
        assertEquals("Session isolation: 3 of 11 scenarios passed, 8 failed.", lines.first())
        assertTrue("FAIL AFTER_NEXT_LOAD: After the next user’s data has loaded" in lines)
        assertTrue("  Data or the name of a user who had signed out was in the state while someone else was signed in." in lines)
        assertTrue(lines.any { it.startsWith("  The state was: user-b [syn:s1:") })
        assertFalse("nothing about scenarios that did not run", "DURING_RESPONSE_WRITE" in failure.message!!)
    }

    @Test
    fun `missing evidence is not reported as a leak`() {
        val failure = assertThrows(AssertionError::class.java) { assertSessionIsolated { InboxSubject(it, guarded = true, tellsLoading = false) } }
        assertEquals("Session isolation: 10 of 11 scenarios passed, the others could not be decided.", failure.message!!.lines().first())
        assertTrue("INCONCLUSIVE SINGLE_SESSION" in failure.message!!)
        assertFalse("FAIL" in failure.message!!)
        assertFalse("viewModelScope" in failure.message!!)
    }

    /** What happens to everybody who forgets it. Without this hint they would look for the reason in their state. */
    @Test
    fun `an app that works in a scope of its own is told so first`() {
        val failure = assertThrows(AssertionError::class.java) {
            assertSessionIsolated { InboxSubject(it, guarded = true, scope = CoroutineScope(it.dispatcher)) }
        }
        val lines = failure.message!!.lines().filter { it.isNotEmpty() }
        assertTrue(lines[0].endsWith("scenarios passed, the others could not be decided."))
        assertTrue(lines[1].startsWith("First of all: the app asked for data from a coroutine outside environment.scope"))
        assertTrue("environment.follow(model.viewModelScope)" in lines[2])
    }

    /** What an ordinary viewModelScope is, with a collector that lives as long as it does. */
    private fun <S : Any> TestEnvironment<S>.ownScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope ->
        follow(scope)
        scope.launch { MutableStateFlow(0).collect { } }
    }

    @Test
    fun `an app keeps its own scope if the test follows it`() {
        assertSessionIsolated { InboxSubject(it, guarded = true, scope = it.ownScope()) }
        assertSessionIsolated(severalThreads = true) { InboxSubject(it, guarded = true, scope = it.ownScope()) }
        val leak = assertThrows(AssertionError::class.java) {
            assertSessionIsolated { InboxSubject(it, guarded = false, scope = it.ownScope()) }
        }
        val usual = assertThrows(AssertionError::class.java) { assertSessionIsolated { InboxSubject(it, guarded = false) } }
        assertEquals("the same verdicts as in the scope of the test", usual.message, leak.message)
    }

    @Test
    fun `a crash in a scope of the app's own is noticed`() {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        val failure = assertThrows(AssertionError::class.java) {
            assertSessionIsolated {
                val scope = it.ownScope()
                val inbox = InboxSubject(it, guarded = true, scope = scope)
                object : SessionSubject<Inbox> by inbox {
                    override fun signOut() {
                        inbox.signOut()
                        scope.launch { error("a crash after sign-out") }
                    }
                }
            }
        }
        assertTrue(EvidenceGap.APP_FAILED.explanation in failure.message!!)
        assertSame(before, Thread.getDefaultUncaughtExceptionHandler())
    }

    /** Cancels at sign-out and never asks whose answer it is. */
    private class CancellingInbox(private val environment: TestEnvironment<Inbox>) : SessionSubject<Inbox> {
        private val inbox = environment.stateFlow(Inbox(), Inbox::loading, { it.error != null }) { "${it.user} ${it.message} ${it.error}" }
        private var token = ""
        private var load: Job? = null

        override fun signIn(login: SyntheticLogin) {
            token = login.token
            inbox.value = Inbox(user = login.user)
        }

        override fun signOut() {
            load?.cancel()
            inbox.value = Inbox()
        }

        override fun requestData() {
            inbox.update { it.copy(loading = true, error = null) }
            load = environment.scope.launch {
                try {
                    val message = environment.backend.respond(token)
                    inbox.update { it.copy(message = message, loading = false) }
                } catch (failure: IOException) {
                    inbox.update { it.copy(loading = false, error = failure.message) }
                }
            }
        }

        override fun exposedState() = inbox.value
    }

    @Test
    fun `cancelling is enough with a client that drops the answer, and only then`() {
        assertSessionIsolated(delivery = DeliveryMode.HONOURS_CANCELLATION) { CancellingInbox(it) }
        val failure = assertThrows(AssertionError::class.java) { assertSessionIsolated { CancellingInbox(it) } }
        assertTrue(failure.message!!.startsWith("Session isolation: 3 of 11 scenarios passed, 8 failed."))
        assertTrue("assertSessionIsolated(delivery = DeliveryMode.HONOURS_CANCELLATION)" in failure.message!!)
        val leak = assertThrows(AssertionError::class.java) { assertSessionIsolated { InboxSubject(it, guarded = false) } }
        assertFalse("no such hint where it would not help", "HONOURS_CANCELLATION" in leak.message!!)
    }

    @Test
    fun `what an app shows elsewhere can be accepted, and nothing else`() {
        assertSessionIsolated(accepted = setOf(EvidenceGap.LOADING_NOT_OBSERVED)) { InboxSubject(it, guarded = true, tellsLoading = false) }
        val leak = assertThrows(AssertionError::class.java) {
            assertSessionIsolated(accepted = setOf(EvidenceGap.LOADING_NOT_OBSERVED)) { InboxSubject(it, guarded = false, tellsLoading = false) }
        }
        assertTrue(leak.message!!.startsWith("Session isolation: 3 of 11 scenarios passed, 8 failed."))
        assertThrows(IllegalArgumentException::class.java) {
            assertSessionIsolated(accepted = setOf(EvidenceGap.LATE_RESPONSE_NOT_DELIVERED)) { InboxSubject(it, guarded = true) }
        }
    }
}
