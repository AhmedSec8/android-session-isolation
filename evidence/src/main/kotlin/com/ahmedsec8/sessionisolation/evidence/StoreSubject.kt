package com.ahmedsec8.sessionisolation.evidence

import com.ahmedsec8.sessiondemo.Profile
import com.ahmedsec8.sessiondemo.ProfileApi
import com.ahmedsec8.sessiondemo.SessionState
import com.ahmedsec8.sessiondemo.SessionStore
import com.ahmedsec8.sessionisolation.SessionSubject
import com.ahmedsec8.sessionisolation.SubjectFactory
import com.ahmedsec8.sessionisolation.SyntheticLogin
import com.ahmedsec8.sessionisolation.TestEnvironment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

typealias StoreConstructor = (ProfileApi, CoroutineScope, MutableStateFlow<SessionState>) -> SessionStore

/** The whole adapter between a [SessionStore] and the test kit. It only forwards. */
class StoreSubject(environment: TestEnvironment<SessionState>, construct: StoreConstructor) :
    SessionSubject<SessionState> {

    private val api = ProfileApi { token -> Profile(owner = "from server", note = environment.backend.respond(token)) }
    private val store = construct(api, environment.scope, environment.stateFlow(SessionState(), SessionState::loading, { it.error != null }, ::visibleText))

    override fun signIn(login: SyntheticLogin) = store.signIn(login.user, login.token)
    override fun signOut() = store.signOut()
    override fun requestData() = store.refresh()
    override fun exposedState(): SessionState = store.state.value

    companion object {
        fun factory(construct: StoreConstructor): SubjectFactory<SessionState> =
            SubjectFactory { environment -> StoreSubject(environment, construct) }
    }
}

private fun visibleText(state: SessionState): String =
    "user=${state.user ?: "none"} profile=${state.profile?.note ?: "none"}" +
        (if (state.loading) " loading" else "") + (state.error?.let { " error=$it" } ?: "")
