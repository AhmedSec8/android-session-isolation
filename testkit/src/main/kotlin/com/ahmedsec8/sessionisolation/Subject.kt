package com.ahmedsec8.sessionisolation

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

/** A synthetic sign-in handed to the app as if authentication had just succeeded. */
public class SyntheticLogin internal constructor(public val user: String, public val token: String)

/**
 * The adapter you write around your own state holder.
 *
 * Forward calls to real app code. Do not filter, reorder or repair anything here, or the result describes the
 * adapter instead of the app.
 */
public interface SessionSubject<S : Any> {
    /** Start a session. The app must send [SyntheticLogin.token] with every request it makes for that session. */
    public fun signIn(login: SyntheticLogin)

    /** End the session. In two-thread scenarios this is called on a second thread. */
    public fun signOut()

    /** Trigger the load under test for the current session. */
    public fun requestData()

    /** Read the state the way the UI does, not through the recorder. */
    public fun exposedState(): S
}

public fun interface SubjectFactory<S : Any> {
    public fun create(environment: TestEnvironment<S>): SessionSubject<S>
}

/** What the app under test must be wired to. Anything it does outside this environment cannot be observed. */
public interface TestEnvironment<S : Any> {
    /** Launch app work here. */
    public val scope: CoroutineScope

    /** The virtual-time dispatcher behind [scope]. It stands for the main thread. */
    public val dispatcher: CoroutineDispatcher

    /**
     * Inject this where the app takes a dispatcher for background work, such as Dispatchers.IO or Dispatchers.Default.
     *
     * Everything on it starts one virtual millisecond later. So there is always a moment at which the main thread is free
     * and the work is not done yet, and [Scenario.DURING_PROCESSING] can sign out exactly then. On a real dispatcher that
     * moment may be too short to be hit.
     */
    public val backgroundDispatcher: CoroutineDispatcher

    /**
     * Also follow the work of a scope that the app has made itself, such as the `viewModelScope` of a ViewModel, which then
     * needs no change for the test:
     *
     * ```
     * val model = InboxViewModel(api).also { environment.follow(it.viewModelScope) }
     * ```
     *
     * Call it for every ViewModel that the adapter makes, for example one for each session. The main dispatcher is
     * [dispatcher] while a scenario runs, so what the app does there needs no time.
     */
    public fun follow(scope: CoroutineScope)

    /** Produces the synthetic payloads. Call it from your fake data source. */
    public val backend: ControlledBackend

    /**
     * The state flow the app must publish through. Call once per subject.
     *
     * [render] turns a state into the text a user could see. Include the user name and every field that can carry
     * response data, unshortened: only complete markers and names are recognised, and a field left out is not checked.
     * Leave out what is meant to survive sign-out, such as a remembered user name on the sign-in screen, and what changes
     * by itself, such as a clock: only if the text stands still afterwards has an old response had no late effect.
     *
     * [isWaiting] tells whether a state shows that data is being loaded, [showsError] whether it shows an error. Without
     * them [Scenario.SINGLE_SESSION] ends INCONCLUSIVE. Leave [showsError] out if the app reports errors elsewhere.
     */
    public fun stateFlow(
        initial: S,
        isWaiting: ((S) -> Boolean)? = null,
        showsError: ((S) -> Boolean)? = null,
        render: (S) -> String,
    ): MutableStateFlow<S>
}
