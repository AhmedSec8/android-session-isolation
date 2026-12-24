package com.ahmedsec8.sessiondemo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * DELIBERATELY VULNERABLE. Do not copy.
 *
 * It looks careful: sign-out clears the state and every write is an atomic `update`. But the response handler never
 * asks whether the session that sent the request is still the current one, so a late response lands in the next
 * user's session.
 */
class StaleAcceptingSessionStore(
    private val api: ProfileApi,
    private val scope: CoroutineScope,
    private val mutableState: MutableStateFlow<SessionState> = MutableStateFlow(SessionState()),
) : SessionStore {
    override val state: StateFlow<SessionState> = mutableState.asStateFlow()

    @Volatile
    private var token: String? = null

    override fun signIn(user: String, token: String) {
        mutableState.update { SessionState(it.generation + 1, user) }
        this.token = token
    }

    override fun signOut() {
        token = null
        mutableState.update { SessionState(it.generation + 1) }
    }

    override fun refresh() {
        val token = token ?: return
        mutableState.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            mutableState.update { it.with(result) }
        }
    }
}
