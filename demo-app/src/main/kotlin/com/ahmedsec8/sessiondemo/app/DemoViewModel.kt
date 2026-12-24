package com.ahmedsec8.sessiondemo.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ahmedsec8.sessiondemo.GenerationGuardedSessionStore
import com.ahmedsec8.sessiondemo.SessionState
import com.ahmedsec8.sessiondemo.SessionStore
import com.ahmedsec8.sessiondemo.StaleAcceptingSessionStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest

enum class Variant { VULNERABLE, FIXED }

/** Owns one real session store per variant. The stores are the classes the isolation checks run against. */
@OptIn(ExperimentalCoroutinesApi::class)
class DemoViewModel : ViewModel() {
    private class Demo(val api: DemoProfileApi, val store: SessionStore) {
        val signIns = mutableMapOf<String, Int>()
    }

    private val mutableVariant = MutableStateFlow(Variant.VULNERABLE)
    private val demos: Map<Variant, Demo> = Variant.entries.associateWith { variant ->
        val api = DemoProfileApi()
        val store = when (variant) {
            Variant.VULNERABLE -> StaleAcceptingSessionStore(api, viewModelScope)
            Variant.FIXED -> GenerationGuardedSessionStore(api, viewModelScope)
        }
        Demo(api, store)
    }

    val variant: StateFlow<Variant> = mutableVariant.asStateFlow()
    val session: Flow<SessionState> = mutableVariant.flatMapLatest { demos.getValue(it).store.state }
    val hasHeldResponse: Flow<Boolean> = mutableVariant.flatMapLatest { demos.getValue(it).api.hasHeld }

    private val demo get() = demos.getValue(mutableVariant.value)

    fun choose(variant: Variant) {
        mutableVariant.value = variant
    }

    fun signIn(user: String) {
        val count = (demo.signIns[user] ?: 0) + 1
        demo.signIns[user] = count
        demo.store.signIn(user, DemoProfileApi.tokenFor(user, session = "${user.last()}$count"))
        demo.store.refresh()
    }

    fun signOut() = demo.store.signOut()

    /** The next request, whoever makes it, waits for [deliverHeldResponse]. */
    fun holdNextResponse() = demo.api.holdNext()

    fun refreshSlowly() {
        holdNextResponse()
        demo.store.refresh()
    }

    fun deliverHeldResponse() = demo.api.deliverOldest()

    companion object {
        const val USER_A = "User A"
        const val USER_B = "User B"
    }
}
