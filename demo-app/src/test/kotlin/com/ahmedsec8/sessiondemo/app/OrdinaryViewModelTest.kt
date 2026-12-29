package com.ahmedsec8.sessiondemo.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ahmedsec8.sessionisolation.SessionSubject
import com.ahmedsec8.sessionisolation.SyntheticLogin
import com.ahmedsec8.sessionisolation.TestEnvironment
import com.ahmedsec8.sessionisolation.assertSessionIsolated
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/** The example from docs/METHOD.md: a ViewModel that makes its own state and is only given another scope. */
class OrdinaryViewModelTest {
    data class Inbox(val user: String? = null, val message: String? = null, val loading: Boolean = false, val error: String? = null)

    fun interface InboxApi {
        suspend fun message(token: String): String
    }

    class InboxViewModel internal constructor(private val api: InboxApi, scope: CoroutineScope, private val guarded: Boolean) : ViewModel(scope) {
        constructor(api: InboxApi) : this(api, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), guarded = true)

        private val _state = MutableStateFlow(Inbox())
        val state = _state.asStateFlow()
        private var token: String? = null

        fun signIn(user: String, token: String) {
            this.token = token
            _state.value = Inbox(user)
        }

        fun signOut() {
            token = null
            _state.value = Inbox()
        }

        fun refresh() {
            val asking = token ?: return
            fun change(block: (Inbox) -> Inbox) = _state.update { if (!guarded || token == asking) block(it) else it }
            change { it.copy(loading = true, error = null) }
            viewModelScope.launch {
                try {
                    val message = api.message(asking)
                    change { it.copy(message = message, loading = false) }
                } catch (failure: IOException) {
                    change { it.copy(loading = false, error = failure.message) }
                }
            }
        }
    }

    private class InboxSubject(environment: TestEnvironment<Inbox>, guarded: Boolean) : SessionSubject<Inbox> {
        private val model = InboxViewModel({ token -> environment.backend.respond(token) }, environment.scope, guarded)
        private val shown = environment.stateFlow(Inbox(), Inbox::loading, { it.error != null }) { "${it.user} ${it.message} ${it.error}" }

        init {
            environment.scope.launch { model.state.collect { shown.value = it } }
        }

        override fun signIn(login: SyntheticLogin) = model.signIn(login.user, login.token)
        override fun signOut() = model.signOut()
        override fun requestData() = model.refresh()
        override fun exposedState() = model.state.value
    }

    @Test
    fun guardedViewModelIsIsolated() = assertSessionIsolated { InboxSubject(it, guarded = true) }

    @Test
    fun unguardedViewModelLeaks() {
        val failure = assertThrows(AssertionError::class.java) { assertSessionIsolated { InboxSubject(it, guarded = false) } }
        assertEquals("Session isolation: 3 of 11 scenarios passed, 8 failed.", failure.message!!.lines().first())
    }
}
