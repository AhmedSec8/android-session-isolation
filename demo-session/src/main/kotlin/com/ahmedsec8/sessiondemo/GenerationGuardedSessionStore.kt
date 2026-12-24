package com.ahmedsec8.sessiondemo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

/**
 * The fix: a response is written only if the session that asked for it is still the current one.
 *
 * The generation lives inside the state value, so `update` compares and writes in one compare-and-set. If the session
 * switches after the check, the compare-and-set fails, the block runs again against the new state and the response is
 * dropped. A generation kept in a separate variable can also work, but only if it changes before the state is cleared
 * and is read again on every retry. Here there is no such order to get wrong.
 */
class GenerationGuardedSessionStore(
    private val api: ProfileApi,
    private val scope: CoroutineScope,
    private val mutableState: MutableStateFlow<SessionState> = MutableStateFlow(SessionState()),
) : SessionStore {
    private class Credential(val generation: Long, val token: String)

    override val state: StateFlow<SessionState> = mutableState.asStateFlow()

    @Volatile
    private var credential: Credential? = null

    override fun signIn(user: String, token: String) {
        val opened = mutableState.updateAndGet { SessionState(it.generation + 1, user) }
        credential = Credential(opened.generation, token)
    }

    override fun signOut() {
        credential = null
        mutableState.update { SessionState(it.generation + 1) }
    }

    override fun refresh() {
        val asking = credential ?: return
        updateIfCurrent(asking) { it.waiting() }
        scope.launch {
            val result = api.answer(asking.token)
            updateIfCurrent(asking) { it.with(result) }
        }
    }

    private fun updateIfCurrent(asking: Credential, change: (SessionState) -> SessionState) =
        mutableState.update { current -> if (current.generation == asking.generation) change(current) else current }
}
