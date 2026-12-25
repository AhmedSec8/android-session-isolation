package com.ahmedsec8.sessiondemo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import java.io.IOException

data class Message(val sender: String, val text: String)

data class MessageListState(
    val session: Int = 0,
    val user: String? = null,
    val messages: List<Message> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
)

sealed interface MessageListEvent {
    data class SignedIn(val user: String) : MessageListEvent
    data object SignedOut : MessageListEvent
    data class LoadStarted(val session: Int) : MessageListEvent
    data class Arrived(val session: Int, val messages: List<Message>) : MessageListEvent
    data class Failed(val session: Int, val reason: String) : MessageListEvent
}

fun interface MessageApi {
    /** @throws IOException if the messages cannot be loaded. */
    suspend fun loadMessages(token: String): List<Message>
}

/** Every event says which session it belongs to, and events of other sessions change nothing. */
fun reduceBySession(state: MessageListState, event: MessageListEvent): MessageListState = when (event) {
    is MessageListEvent.SignedIn -> MessageListState(state.session + 1, event.user)
    MessageListEvent.SignedOut -> MessageListState(state.session + 1)
    is MessageListEvent.LoadStarted -> if (event.session == state.session) state.copy(loading = true, error = null) else state
    is MessageListEvent.Arrived ->
        if (event.session == state.session) state.copy(messages = event.messages, loading = false, error = null) else state
    is MessageListEvent.Failed -> if (event.session == state.session) state.copy(loading = false, error = event.reason) else state
}

/**
 * DELIBERATELY VULNERABLE. Do not copy.
 *
 * Merges whatever arrives into the list. The first entries stay correct; the foreign ones end up below them.
 */
fun reduceByMerging(state: MessageListState, event: MessageListEvent): MessageListState = when (event) {
    is MessageListEvent.SignedIn -> MessageListState(state.session + 1, event.user)
    MessageListEvent.SignedOut -> MessageListState(state.session + 1)
    is MessageListEvent.LoadStarted -> state.copy(loading = true, error = null)
    is MessageListEvent.Arrived -> state.copy(messages = (state.messages + event.messages).distinct(), loading = false, error = null)
    is MessageListEvent.Failed -> state.copy(loading = false, error = event.reason)
}

/** A second kind of state holder: a list instead of a card, and one pure function for every change. */
class MessageListStore(
    private val api: MessageApi,
    private val scope: CoroutineScope,
    private val mutableState: MutableStateFlow<MessageListState> = MutableStateFlow(MessageListState()),
    private val reduce: (MessageListState, MessageListEvent) -> MessageListState = ::reduceBySession,
) {
    val state: StateFlow<MessageListState> = mutableState.asStateFlow()

    /** The number and the token of a session belong together. Read one after the other, they could be of two sessions. */
    private class Credential(val session: Int, val token: String)

    @Volatile
    private var credential: Credential? = null

    fun signIn(user: String, token: String) {
        credential = null
        val session = handle(MessageListEvent.SignedIn(user)).session
        credential = Credential(session, token)
    }

    fun signOut() {
        credential = null
        handle(MessageListEvent.SignedOut)
    }

    fun refresh() {
        val (session, token) = credential?.let { it.session to it.token } ?: return
        handle(MessageListEvent.LoadStarted(session))
        scope.launch {
            handle(
                try {
                    MessageListEvent.Arrived(session, api.loadMessages(token))
                } catch (failure: IOException) {
                    MessageListEvent.Failed(session, failure.message ?: "The messages could not be loaded")
                },
            )
        }
    }

    private fun handle(event: MessageListEvent) = mutableState.updateAndGet { reduce(it, event) }
}
