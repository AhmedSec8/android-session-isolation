package com.ahmedsec8.sessiondemo.app

import com.ahmedsec8.sessiondemo.Profile
import com.ahmedsec8.sessiondemo.ProfileApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Local synthetic data. Answers at once, unless [holdNext] was called; then the answer waits for [deliverOldest]. */
class DemoProfileApi : ProfileApi {
    private var holdNext = false
    private val held = ArrayDeque<CompletableDeferred<Unit>>()
    private val mutableHasHeld = MutableStateFlow(false)
    val hasHeld: StateFlow<Boolean> = mutableHasHeld.asStateFlow()

    fun holdNext() {
        holdNext = true
    }

    fun deliverOldest() {
        held.removeFirstOrNull()?.complete(Unit)
        mutableHasHeld.value = held.isNotEmpty()
    }

    override suspend fun loadProfile(token: String): Profile {
        if (holdNext) {
            holdNext = false
            val gate = CompletableDeferred<Unit>()
            held += gate
            mutableHasHeld.value = true
            gate.await()
        }
        val (owner, session) = token.removePrefix(PREFIX).split('/')
        return Profile(owner, note = noteOf(session))
    }

    companion object {
        private const val PREFIX = "demo-token:"

        /** [session] is "A1" for user A's first sign-in, "A2" for the second. Its data differs even for the same user. */
        fun tokenFor(user: String, session: String) = "$PREFIX$user/$session"
        fun noteOf(session: String) = "Private note $session"
    }
}
