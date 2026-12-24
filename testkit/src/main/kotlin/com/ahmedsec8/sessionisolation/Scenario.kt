package com.ahmedsec8.sessionisolation

import kotlinx.serialization.Serializable

/**
 * Where in the session switch the old session's response lands.
 *
 * Run all of them, or those with [needsTwoThreads] = false if every session change and every state write of the app
 * is confined to one thread, usually the main thread. A PASS in a single scenario says little: each one catches
 * mistakes that the others miss.
 *
 * [planCase] is the case number used in reports for clients. [attempts] is how many orderings one case needs.
 */
@Serializable
public enum class Scenario(
    public val title: String,
    public val question: String,
    public val needsTwoThreads: Boolean,
    public val planCase: String? = null,
    public val attempts: Int = 1,
) {
    AFTER_NEXT_LOAD(
        title = "After the next user’s data has loaded",
        question = "User B is signed in and sees their own data. Then user A’s response arrives. Does it replace B’s data?",
        needsTwoThreads = false,
        planCase = "A01",
    ),
    BEFORE_NEXT_LOAD(
        title = "Before the next user’s data has loaded",
        question = "User B has just signed in and nothing has loaded yet. Does user A’s response fill the gap?",
        needsTwoThreads = false,
    ),
    WHILE_SIGNED_OUT(
        title = "While nobody is signed in",
        question = "User A has signed out and nobody has signed in. Does the response reach the sign-in screen, or wait " +
            "somewhere for the next user?",
        needsTwoThreads = false,
        planCase = "A03",
    ),
    SAME_USER_AFTER_LOAD(
        title = "Same user signs back in, after their data has loaded",
        question = "The response belongs to the user’s previous session. Does the app compare sessions, or only user ids?",
        needsTwoThreads = false,
        planCase = "A02",
    ),
    SAME_USER_BEFORE_LOAD(
        title = "Same user signs back in, before their data has loaded",
        question = "The same, but the new session has nothing of its own to show yet.",
        needsTwoThreads = false,
    ),
    DURING_RESPONSE_WRITE(
        title = "The session switches just before the response is written",
        question = "The response has passed the app’s checks. The session switches at that moment. Does the write still land?",
        needsTwoThreads = true,
    ),
    BEFORE_SIGN_OUT_WRITE(
        title = "Sign-out is about to clear the state",
        question = "The response arrives while sign-out is running but has not cleared the state yet. Can a check made now " +
            "lead to a write after the state is cleared? An app with no check at all passes here, because its write lands first.",
        needsTwoThreads = true,
    ),
    AFTER_SIGN_OUT_WRITE(
        title = "Sign-out has just cleared the state",
        question = "The state is cleared but sign-out has not finished. Does the response still count as current?",
        needsTwoThreads = true,
    ),
    NEXT_LOAD_PENDING(
        title = "While the next user’s request is still waiting",
        question = "User B has asked for their data and is waiting. Does user A’s response end the wait, or fill B’s screen?",
        needsTwoThreads = false,
        planCase = "A04",
    ),
    OLD_REQUEST_FAILS(
        title = "The old request fails after the next user’s data has loaded",
        question = "User A’s request ends in an error while user B is signed in. Does B see A’s error, or lose their own data?",
        needsTwoThreads = false,
        planCase = "A05",
    ),
    RAPID_SWITCHES(
        title = "Two old responses after quick switches from A to B to A",
        question = "Both earlier sessions left a request behind. Are both answers dropped, in either order?",
        needsTwoThreads = false,
        planCase = "A06",
        attempts = 2,
    ),
    UPDATE_BEFORE_SIGN_OUT(
        title = "A valid update just before sign-out",
        question = "The response arrives while its session is still active. Is it shown, and gone after sign-out? " +
            "A fix that drops valid updates fails here.",
        needsTwoThreads = false,
        planCase = "A07",
    ),
    SINGLE_SESSION(
        title = "One session: success, error, retry",
        question = "Does ordinary use still work? The screen must show its data, wait, report a current error and recover from it.",
        needsTwoThreads = false,
        planCase = "A08",
    ),
    DURING_PROCESSING(
        title = "The session ends while the app is still working on the response",
        question = "The response arrived in time and may have passed the app’s checks. The app then parses it on another " +
            "thread, or waits for something, and the user signs out. Does the rest of the work still reach the state?",
        needsTwoThreads = false,
        attempts = 3,
    ),
}

/** How a held response behaves when the app cancels the coroutine that is waiting for it. */
@Serializable
public enum class DeliveryMode(public val title: String) {
    /** The caller still resumes with the response, like a callback bridge that ignores cancellation. */
    SURVIVES_CANCELLATION("response survives cancellation"),

    /** A cancelled caller never sees the response, like a well-behaved suspending client. */
    HONOURS_CANCELLATION("response honours cancellation"),
}
