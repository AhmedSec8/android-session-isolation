package com.ahmedsec8.sessionisolation.evidence

import com.ahmedsec8.sessiondemo.GenerationGuardedSessionStore
import com.ahmedsec8.sessiondemo.Profile
import com.ahmedsec8.sessiondemo.ProfileApi
import com.ahmedsec8.sessiondemo.SessionState
import com.ahmedsec8.sessiondemo.StaleAcceptingSessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.time.Duration.Companion.seconds

/**
 * The same interleaving with nothing simulated but the data: OkHttp, a loopback server and real threads.
 *
 * It shows that the defect is a property of the store, not an artefact of virtual time or of the fake backend.
 */
class RealHttpTest {
    @Test
    fun `over real HTTP the vulnerable store shows user A's profile to user B`() =
        assertEquals(SessionState(generation = 3, user = "user-b", profile = profileOf("a")), finalState(::StaleAcceptingSessionStore))

    @Test
    fun `over real HTTP the fixed store keeps user B's profile`() =
        assertEquals(SessionState(generation = 3, user = "user-b", profile = profileOf("b")), finalState(::GenerationGuardedSessionStore))

    private fun finalState(construct: StoreConstructor): SessionState {
        val requestOfAArrived = CountDownLatch(1)
        val answerA = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val token = request.headers["Authorization"].orEmpty()
                if (token == "a") {
                    requestOfAArrived.countDown()
                    check(answerA.await(10, TimeUnit.SECONDS)) { "The test never released A's response" }
                }
                return MockResponse.Builder().body("profile of $token").build()
            }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = construct(OkHttpProfileApi(server), scope, MutableStateFlow(SessionState()))
            store.signIn("user-a", token = "a")
            store.refresh()
            check(requestOfAArrived.await(10, TimeUnit.SECONDS)) { "A's request never reached the server" }
            store.signOut()
            store.signIn("user-b", token = "b")
            store.refresh()
            return runBlocking {
                withTimeout(10.seconds) {
                    store.state.first { it.profile == profileOf("b") }
                    val handlers: List<Job> = scope.coroutineContext.job.children.toList()
                    answerA.countDown()
                    handlers.forEach { it.join() }
                    store.state.value
                }
            }
        } finally {
            answerA.countDown()
            scope.cancel()
            server.close()
        }
    }

    private fun profileOf(token: String) = Profile("from server", "profile of $token")

    /** A hand-written callback bridge of the kind found in many apps. */
    private class OkHttpProfileApi(private val server: MockWebServer) : ProfileApi {
        private val client = OkHttpClient()

        override suspend fun loadProfile(token: String): Profile = suspendCoroutine { continuation ->
            val request = Request.Builder().url(server.url("/profile")).header("Authorization", token).build()
            client.newCall(request).enqueue(object : Callback {
                override fun onResponse(call: Call, response: Response) =
                    continuation.resume(Profile("from server", response.use { it.body.string() }))

                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            })
        }
    }
}
