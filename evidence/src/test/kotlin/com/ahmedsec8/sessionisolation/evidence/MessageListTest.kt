package com.ahmedsec8.sessionisolation.evidence

import com.ahmedsec8.sessiondemo.Message
import com.ahmedsec8.sessiondemo.MessageListEvent
import com.ahmedsec8.sessiondemo.MessageListState
import com.ahmedsec8.sessiondemo.MessageListStore
import com.ahmedsec8.sessiondemo.reduceByMerging
import com.ahmedsec8.sessiondemo.reduceBySession
import com.ahmedsec8.sessionisolation.EvidenceGap
import com.ahmedsec8.sessionisolation.Judge
import com.ahmedsec8.sessionisolation.Judgement
import com.ahmedsec8.sessionisolation.Scenario
import com.ahmedsec8.sessionisolation.SessionIsolationCheck
import com.ahmedsec8.sessionisolation.SubjectFactory
import com.ahmedsec8.sessionisolation.Verdict
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same judge on a state holder with a different shape. */
class MessageListTest {
    private fun judge(run: ScenarioAttempt, factory: SubjectFactory<MessageListState>): Judgement =
        Judge.judge(SessionIsolationCheck(factory = factory).run(run.scenario, attempt = run.attempt))

    private fun judge(run: ScenarioAttempt, reduce: (MessageListState, MessageListEvent) -> MessageListState) =
        judge(run, MessageListSubject.factory(reduce))

    @Test
    fun `the list that ignores foreign events passes every scenario`() {
        for (run in ScenarioAttempt.all) assertEquals("$run", Verdict.PASS, judge(run, ::reduceBySession).verdict)
    }

    /** A screen that loads as soon as it sees a new user asks while the store is still signing that user in. */
    @Test
    fun `nobody's messages are asked for with the token of the user before`() = runBlocking {
        val asked = mutableListOf<Pair<String?, String>>()
        lateinit var store: MessageListStore
        val scope = CoroutineScope(Dispatchers.Unconfined)
        store = MessageListStore({ token -> emptyList<Message>().also { asked += store.state.value.user to token } }, scope)
        val screen = scope.launch { store.state.map { it.user }.distinctUntilChanged().collect { store.refresh() } }
        store.signIn("A", "token of A")
        store.refresh()
        store.signIn("B", "token of B") // without a sign-out in between
        store.refresh()
        screen.cancel()
        assertEquals(listOf("A" to "token of A", "B" to "token of B"), asked)
    }

    @Test
    fun `an old message below correct ones is found`() {
        val violation = judge(ScenarioAttempt(Scenario.AFTER_NEXT_LOAD, 1), ::reduceByMerging).firstViolation!!
        assertTrue(violation.stateText, "messages=[Welcome, [syn:s2:r3], [syn:s1:r2]]" in violation.stateText)
        assertEquals("[syn:s1:r2]", violation.marker)
    }

    @Test
    fun `an old message on the signed-out screen is found`() {
        assertEquals(Verdict.FAIL, judge(ScenarioAttempt(Scenario.WHILE_SIGNED_OUT, 1), ::reduceByMerging).verdict)
    }

    @Test
    fun `an adapter that reads only the first message proves nothing`() {
        val firstOnly = SubjectFactory<MessageListState> { environment ->
            MessageListSubject(environment, ::reduceBySession) { "user=${it.user} first=${it.messages.firstOrNull()?.text}" }
        }
        val judgement = judge(ScenarioAttempt(Scenario.AFTER_NEXT_LOAD, 1), firstOnly)
        assertEquals(Verdict.INCONCLUSIVE, judgement.verdict)
        assertTrue(EvidenceGap.BASELINE_NOT_SEEN in judgement.gaps)
    }
}
