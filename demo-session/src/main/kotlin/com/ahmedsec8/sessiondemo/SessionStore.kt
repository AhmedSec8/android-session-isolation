package com.ahmedsec8.sessiondemo

import kotlinx.coroutines.flow.StateFlow
import java.io.IOException

data class Profile(val owner: String, val note: String)

/**
 * What the screen renders.
 *
 * [generation] changes on every sign-in and sign-out. Two sessions of the same user have different generations.
 */
data class SessionState(
    val generation: Long = 0,
    val user: String? = null,
    val profile: Profile? = null,
    val loading: Boolean = false,
    val error: String? = null,
) {
    /** A new request is on its way. The last profile stays on display until there is an answer. */
    fun waiting(): SessionState = copy(loading = true, error = null)

    fun with(result: LoadResult): SessionState = when (result) {
        is LoadResult.Loaded -> copy(profile = result.profile, loading = false, error = null)
        is LoadResult.Failed -> copy(loading = false, error = result.message)
    }
}

sealed interface LoadResult {
    data class Loaded(val profile: Profile) : LoadResult
    data class Failed(val message: String) : LoadResult
}

/** Returns the profile of whoever [token][loadProfile] belongs to, like a real server would. */
fun interface ProfileApi {
    /** @throws IOException if the profile cannot be loaded. */
    suspend fun loadProfile(token: String): Profile
}

/** An error is an answer like any other: it belongs to the session that asked. */
suspend fun ProfileApi.answer(token: String): LoadResult = try {
    LoadResult.Loaded(loadProfile(token))
} catch (failure: IOException) {
    LoadResult.Failed(failure.message ?: "The profile could not be loaded")
}

/** The session logic shared by the Android screen and the isolation checks. */
interface SessionStore {
    val state: StateFlow<SessionState>
    fun signIn(user: String, token: String)
    fun signOut()
    fun refresh()
}
