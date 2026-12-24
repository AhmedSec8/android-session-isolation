package com.ahmedsec8.sessiondemo.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ahmedsec8.sessionisolation.Judge
import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.SessionIsolationCheck
import com.ahmedsec8.sessionisolation.SessionSubject
import com.ahmedsec8.sessionisolation.SyntheticLogin
import com.ahmedsec8.sessionisolation.TestEnvironment
import com.ahmedsec8.sessionisolation.Verdict
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/** The example from the README: checking an ordinary ViewModel through its constructor, with no production changes. */
class ViewModelIsolationTest {
    data class Inbox(
        val user: String? = null,
        val session: Int = 0,
        val message: String? = null,
        val loading: Boolean = false,
        val error: String? = null,
    )

    class InboxViewModel(
        private val fetchMessage: suspend (token: String) -> String,
        private val guarded: Boolean,
        private val inbox: MutableStateFlow<Inbox>,
        scope: CoroutineScope,
    ) : ViewModel(scope) {
        val state: StateFlow<Inbox> = inbox
        private var token = ""

        fun signIn(user: String, token: String) {
            this.token = token
            inbox.update { Inbox(user, it.session + 1) }
        }

        fun signOut() = inbox.update { Inbox(session = it.session + 1) }

        fun refresh() {
            val session = inbox.value.session
            fun change(block: (Inbox) -> Inbox) = inbox.update { if (!guarded || it.session == session) block(it) else it }
            change { it.copy(loading = true, error = null) }
            viewModelScope.launch {
                try {
                    val message = fetchMessage(token)
                    change { it.copy(message = message, loading = false) }
                } catch (failure: IOException) {
                    change { it.copy(loading = false, error = failure.message) }
                }
            }
        }
    }

    private class InboxSubject(environment: TestEnvironment<Inbox>, guarded: Boolean) : SessionSubject<Inbox> {
        private val model = InboxViewModel(
            fetchMessage = environment.backend::respond,
            guarded = guarded,
            inbox = environment.stateFlow(Inbox(), Inbox::loading, { it.error != null }) { "user=${it.user} message=${it.message} error=${it.error}" },
            scope = environment.scope,
        )

        override fun signIn(login: SyntheticLogin) = model.signIn(login.user, login.token)
        override fun signOut() = model.signOut()
        override fun requestData() = model.refresh()
        override fun exposedState() = model.state.value
    }

    /** One verdict for each order of events that the scenario has. */
    private fun verdicts(scenario: Scenario, guarded: Boolean): Set<Verdict> = (1..scenario.attempts).map { attempt ->
        Judge.judge(SessionIsolationCheck { InboxSubject(it, guarded) }.run(scenario, attempt = attempt)).verdict
    }.toSet()

    // This ViewModel lives on the main thread, so the scenarios that need a second thread cannot happen to it.
    private val scenarios = Scenario.entries.filter { !it.needsTwoThreads }

    // In the first two no old response arrives. In the third one this ViewModel is done before the user can sign out.
    private val harmless = setOf(Scenario.UPDATE_BEFORE_SIGN_OUT, Scenario.SINGLE_SESSION, Scenario.DURING_PROCESSING)

    @Test
    fun unguardedViewModelLeaks() = (scenarios - harmless).forEach { assertEquals("$it", setOf(Verdict.FAIL), verdicts(it, guarded = false)) }

    @Test
    fun guardedViewModelIsIsolated() = scenarios.forEach { assertEquals("$it", setOf(Verdict.PASS), verdicts(it, guarded = true)) }
}
