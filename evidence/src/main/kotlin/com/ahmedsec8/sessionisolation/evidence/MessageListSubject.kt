package com.ahmedsec8.sessionisolation.evidence

import com.ahmedsec8.sessiondemo.Message
import com.ahmedsec8.sessiondemo.MessageApi
import com.ahmedsec8.sessiondemo.MessageListEvent
import com.ahmedsec8.sessiondemo.MessageListState
import com.ahmedsec8.sessiondemo.MessageListStore
import com.ahmedsec8.sessionisolation.SessionSubject
import com.ahmedsec8.sessionisolation.SubjectFactory
import com.ahmedsec8.sessionisolation.SyntheticLogin
import com.ahmedsec8.sessionisolation.TestEnvironment

typealias MessageListFactory = SubjectFactory<MessageListState>

/** The adapter for the message list. Same driver, same judge as [StoreSubject]; only this wiring is different. */
class MessageListSubject(
    environment: TestEnvironment<MessageListState>,
    reduce: (MessageListState, MessageListEvent) -> MessageListState,
    render: (MessageListState) -> String = ::everyMessage,
) : SessionSubject<MessageListState> {

    /** The first message is the same for everyone, so whoever looks only at the top of the list sees nothing wrong. */
    private val api = MessageApi { token ->
        listOf(Message("Team", "Welcome"), Message("Private", environment.backend.respond(token)))
    }
    private val store =
        MessageListStore(api, environment.scope, environment.stateFlow(MessageListState(), MessageListState::loading, { it.error != null }, render), reduce)

    override fun signIn(login: SyntheticLogin) = store.signIn(login.user, login.token)
    override fun signOut() = store.signOut()
    override fun requestData() = store.refresh()
    override fun exposedState(): MessageListState = store.state.value

    companion object {
        fun factory(reduce: (MessageListState, MessageListEvent) -> MessageListState): SubjectFactory<MessageListState> =
            SubjectFactory { environment -> MessageListSubject(environment, reduce) }

        fun everyMessage(state: MessageListState): String =
            "user=${state.user ?: "none"} messages=${state.messages.joinToString(prefix = "[", postfix = "]") { it.text }}" +
                (if (state.loading) " loading" else "") + (state.error?.let { " error=$it" } ?: "")
    }
}
