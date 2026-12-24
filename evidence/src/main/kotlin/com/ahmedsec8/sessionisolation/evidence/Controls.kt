package com.ahmedsec8.sessionisolation.evidence

import com.ahmedsec8.sessiondemo.LoadResult
import com.ahmedsec8.sessiondemo.Profile
import com.ahmedsec8.sessiondemo.ProfileApi
import com.ahmedsec8.sessiondemo.SessionState
import com.ahmedsec8.sessiondemo.SessionStore
import com.ahmedsec8.sessiondemo.answer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/*
 * Stores that exist to test the tool, not the app. Each one breaks, or avoids breaking, in one specific way.
 * They share this skeleton; only the marked decision differs.
 */
abstract class ControlStore(
    protected val api: ProfileApi,
    protected val scope: CoroutineScope,
    protected val flow: MutableStateFlow<SessionState>,
) : SessionStore {
    override val state: StateFlow<SessionState> get() = flow

    @Volatile
    protected var token: String? = null

    override fun signIn(user: String, token: String) {
        flow.update { SessionState(it.generation + 1, user) }
        this.token = token
    }

    override fun signOut() {
        token = null
        flow.update { SessionState(it.generation + 1) }
    }
}

/** Correct by a different design: one lock around both the check and the write, and around every session change. */
class LockGuardedStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    private val lock = Any()

    override fun signIn(user: String, token: String) = synchronized(lock) { super.signIn(user, token) }
    override fun signOut() = synchronized(lock) { super.signOut() }

    override fun refresh() {
        val (generation, token) = synchronized(lock) {
            val token = token ?: return
            flow.value = flow.value.waiting()
            flow.value.generation to token
        }
        scope.launch {
            val result = api.answer(token)
            synchronized(lock) {
                if (flow.value.generation == generation) flow.value = flow.value.with(result)
            }
        }
    }
}

/** Wrong: compares the user, so a previous session of the same user is accepted. */
class UserIdGuardedStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    override fun refresh() {
        val token = token ?: return
        val user = flow.value.user
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            flow.update { if (it.user == user) it.with(result) else it }
        }
    }
}

/** Wrong: the right comparison, but the write is a separate step. */
class CheckThenWriteStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    override fun refresh() {
        val token = token ?: return
        val generation = flow.value.generation
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            val current = flow.value
            if (current.generation == generation) flow.value = current.with(result)
        }
    }
}

/** Wrong even on one thread: between the check and the write the coroutine is suspended, and the user can sign out. */
class SuspendsAfterCheckStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    override fun refresh() {
        val token = token ?: return
        val generation = flow.value.generation
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            if (flow.value.generation != generation) return@launch
            delay(100)
            flow.update { it.with(result) }
        }
    }
}

/** Wrong: the write is locked, but the check it relies on was made before taking the lock. */
class CheckOutsideLockStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    private val lock = Any()

    override fun signIn(user: String, token: String) = synchronized(lock) { super.signIn(user, token) }
    override fun signOut() = synchronized(lock) { super.signOut() }

    override fun refresh() {
        val token = token ?: return
        val generation = flow.value.generation
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            val current = flow.value
            if (current.generation == generation) synchronized(lock) { flow.value = current.with(result) }
        }
    }
}

/** Wrong: keeps the generation outside the state and advances it only after the state has been cleared. */
open class SeparateGenerationStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    @Volatile
    private var generation = 0

    override fun signOut() {
        super.signOut()
        generation++
    }

    override fun refresh() {
        val token = token ?: return
        val asking = generation
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            flow.update { if (generation == asking) it.with(result) else it }
        }
    }
}

/** The same defect behind a sign-out that first hides the user name and only then clears the rest. */
class TwoStepSignOutStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    SeparateGenerationStore(api, scope, flow) {
    override fun signOut() {
        flow.update { it.copy(user = null) }
        super.signOut()
    }
}

/** Wrong: compares the user and the request order, and so misses a returning user who has not asked for anything yet. */
class LatestRequestOfUserWinsStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    @Volatile
    private var latest = 0

    override fun refresh() {
        val token = token ?: return
        val user = flow.value.user
        val request = latest + 1
        latest = request
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            flow.update { if (it.user == user && latest == request) it.with(result) else it }
        }
    }
}

/** Wrong: accepts a response unless a newer request exists, so it is safe only once the next session has asked. */
class LatestRequestWinsStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    @Volatile
    private var latest = 0

    override fun refresh() {
        val token = token ?: return
        val request = latest + 1
        latest = request
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            flow.update { if (latest == request) it.with(result) else it }
        }
    }
}

/** Wrong: guards the state, but not the in-memory cache that the next refresh shows first. */
class UnguardedCacheStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    @Volatile
    private var cache: Profile? = null

    override fun signOut() {
        cache = null
        super.signOut()
    }

    override fun refresh() {
        val token = token ?: return
        val generation = flow.value.generation
        cache?.let { cached -> flow.update { it.copy(profile = cached) } }
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            if (result is LoadResult.Loaded) cache = result.profile
            flow.update { if (it.generation == generation) it.with(result) else it }
        }
    }
}

/** Wrong: takes any answer while the current session is waiting for one, whoever asked. */
class AnyAnswerWhileWaitingStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    override fun refresh() {
        val token = token ?: return
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            flow.update { if (it.loading) it.with(result) else it }
        }
    }
}

/** Wrong: guards data, but not errors. */
class UnguardedErrorStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    override fun refresh() {
        val token = token ?: return
        val generation = flow.value.generation
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            flow.update { if (result is LoadResult.Failed || it.generation == generation) it.with(result) else it }
        }
    }
}

/** Wrong in the other direction: keeps the first answer of a session and drops valid updates. */
class FirstAnswerOnlyStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    override fun refresh() {
        val token = token ?: return
        val generation = flow.value.generation
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            flow.update {
                when {
                    it.generation != generation -> it
                    it.profile == null || result is LoadResult.Failed -> it.with(result)
                    else -> it.copy(loading = false, error = null)
                }
            }
        }
    }
}

/** Wrong: isolates sessions, but swallows a current error and waits forever. */
class SwallowsErrorsStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    override fun refresh() {
        val token = token ?: return
        val generation = flow.value.generation
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            flow.update { if (it.generation == generation && result is LoadResult.Loaded) it.with(result) else it }
        }
    }
}

/** Wrong: guards the state, but not the in-memory cache that sign-in shows first. */
class CacheShownAtSignInStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    @Volatile
    private var cache: Profile? = null

    override fun signIn(user: String, token: String) {
        super.signIn(user, token)
        flow.update { it.copy(profile = cache) }
    }

    override fun signOut() {
        cache = null
        super.signOut()
    }

    override fun refresh() {
        val token = token ?: return
        val generation = flow.value.generation
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            if (result is LoadResult.Loaded) cache = result.profile
            flow.update { if (it.generation == generation) it.with(result) else it }
        }
    }
}

/** Wrong: publishes first, then notices the mistake and restores the previous state at once. */
class CommitThenRevertStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    override fun refresh() {
        val token = token ?: return
        val generation = flow.value.generation
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            val previous = flow.getAndUpdate { it.with(result) }
            if (previous.generation != generation) flow.value = previous
        }
    }
}

/** Wrong: rejects late responses, but leaves the last profile in the state after sign-out. */
class KeepsDataAfterSignOutStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    override fun signOut() {
        token = null
        flow.update { it.copy(generation = it.generation + 1, user = null) }
    }

    override fun refresh() {
        val token = token ?: return
        val generation = flow.value.generation
        flow.update { it.waiting() }
        scope.launch {
            val result = api.answer(token)
            flow.update { if (it.generation == generation) it.with(result) else it }
        }
    }
}

/** Relies only on cancelling the request when the session ends. */
class CancelOnlyStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    ControlStore(api, scope, flow) {
    @Volatile
    private var pending: Job? = null

    override fun signOut() {
        pending?.cancel()
        super.signOut()
    }

    override fun refresh() {
        val token = token ?: return
        flow.update { it.waiting() }
        pending = scope.launch {
            val result = api.answer(token)
            flow.update { it.with(result) }
        }
    }
}

/** Hides from the recorder: a [CommitThenRevertStore] publishing through a flow the recorder never sees. */
class UnrecordedStore(api: ProfileApi, scope: CoroutineScope, @Suppress("UNUSED_PARAMETER") recorded: MutableStateFlow<SessionState>) :
    SessionStore by CommitThenRevertStore(api, scope, MutableStateFlow(SessionState()))

/** Correct, but works in a scope of its own, so nobody can tell when it is done with a response. */
class DetachedScopeStore(api: ProfileApi, scope: CoroutineScope, flow: MutableStateFlow<SessionState>) :
    SessionStore by LockGuardedStore(api, CoroutineScope(scope.coroutineContext + Job()), flow)

/** Any store, with two requests behind every refresh instead of one. */
fun twoRequests(construct: StoreConstructor): StoreConstructor = { api, scope, flow ->
    val inOrder = ProfileApi { token ->
        api.loadProfile(token)
        api.loadProfile(token)
    }
    construct(inOrder, scope, flow)
}
