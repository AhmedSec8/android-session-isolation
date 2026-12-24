package com.ahmedsec8.sessionisolation

import com.ahmedsec8.sessionisolation.TraceEvent.Checkpoint
import com.ahmedsec8.sessionisolation.TraceEvent.HandlerChecked
import com.ahmedsec8.sessionisolation.TraceEvent.WorkChecked
import com.ahmedsec8.sessionisolation.TraceEvent.RequestReceived
import com.ahmedsec8.sessionisolation.TraceEvent.ResponseDelivered
import com.ahmedsec8.sessionisolation.TraceEvent.SessionEnded
import com.ahmedsec8.sessionisolation.TraceEvent.SessionStarted
import com.ahmedsec8.sessionisolation.TraceEvent.SignOutStarted
import com.ahmedsec8.sessionisolation.TraceEvent.StateCommitted
import com.ahmedsec8.sessionisolation.TraceEvent.WindowClosed
import com.ahmedsec8.sessionisolation.TraceEvent.WindowOpened
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Hand-written traces, so these tests do not depend on the driver being right. */
class JudgeTest {
    private val clean: List<TraceEvent> = listOf(
        SessionStarted(1, "user-a"),
        RequestReceived(1, 1, "A0"),
        ResponseDelivered(1),
        write("A0", "user-a"),
        read("A0", "user-a"),
        RequestReceived(2, 1, "A1"),
        SignOutStarted(1),
        write(),
        SessionEnded(1),
        read(),
        SessionStarted(2, "user-b"),
        RequestReceived(3, 2, "B1"),
        ResponseDelivered(3),
        write("B1", "user-b"),
        read("B1", "user-b"),
        WindowOpened(WindowKind.OLD_RESPONSE),
        ResponseDelivered(2),
        WindowClosed(WindowKind.OLD_RESPONSE),
        WindowOpened(WindowKind.IDLE),
        WindowClosed(WindowKind.IDLE),
        read("B1", "user-b"),
        HandlerChecked(1, finished = true),
        HandlerChecked(2, finished = true),
        HandlerChecked(3, finished = true),
        WorkChecked(unfinished = 0),
    )

    @Test
    fun `complete evidence without exposure passes`() = assertEquals(Verdict.PASS, judge(clean).verdict)

    @Test
    fun `losing any single event the verdict rests on never leaves a pass`() {
        // The read after sign-out can only cause a FAIL. Lost writes are noticed because the state holder counts them itself.
        val essential = clean.indices.filter { clean[it] != read() }

        assertEquals(clean.size - 1, essential.size)
        for (index in essential) {
            val verdict = judge(clean.filterIndexed { i, _ -> i != index }, writes = writesInClean).verdict
            assertNotEquals("removing event ${index + 1}: ${clean[index]}", Verdict.PASS, verdict)
        }
    }

    @Test
    fun `one foreign write at any point after sign-out fails, even if it is replaced at once`() {
        for (foreign in listOf("A1", "user-a")) {
            for (index in clean.indexOf(SessionEnded(1)) + 1..clean.size) {
                val judgement = judge(clean.take(index) + write(foreign) + clean.drop(index))
                assertEquals("$foreign inserted at ${index + 1}", Verdict.FAIL, judgement.verdict)
                assertEquals(index + 1, judgement.firstViolation?.seq)
            }
        }
    }

    @Test
    fun `a violation outweighs missing evidence, and what is missing is still reported`() {
        val cutOff = clean.takeWhile { it != ResponseDelivered(2) } + ResponseDelivered(2) + write("A1")
        val judgement = judge(cutOff, closed = false)
        assertEquals(Verdict.FAIL, judgement.verdict)
        assertEquals("A1", judgement.firstViolation?.marker)
        assertEquals(true, EvidenceGap.TRACE_INCOMPLETE in judgement.gaps && EvidenceGap.WORK_NOT_FINISHED in judgement.gaps)
    }

    @Test
    fun `a recording that lost, repeated or never closed an event is inconclusive`() {
        val lost = entries(clean - write("B1", "user-b"), writesInClean) // renumbered without a hole, so only the count tells
        val repeated = entries(clean).let { it.take(5) + it[4] + it.drop(5) }
        val open = entries(clean).dropLast(1)
        for ((name, entries) in mapOf("lost" to lost, "repeated" to repeated, "open" to open)) {
            val judgement = Judge.judge(Trace(Scenario.AFTER_NEXT_LOAD, DeliveryMode.SURVIVES_CANCELLATION, entries))
            assertEquals(name, Verdict.INCONCLUSIVE, judgement.verdict)
            assertEquals(name, listOf(EvidenceGap.TRACE_INCOMPLETE), judgement.gaps)
        }
    }

    @Test
    fun `an update that was tried and refused is not an exposure`() {
        val refused = TraceEvent.CommitRejected("A1", listOf("A1"))
        val index = clean.indexOf(ResponseDelivered(2)) + 1
        assertEquals(Verdict.PASS, judge(clean.take(index) + refused + clean.drop(index)).verdict)
    }

    @Test
    fun `a response the backend released but nobody received proves nothing`() {
        val released = clean.map { if (it == ResponseDelivered(2)) TraceEvent.ResponseReleased(2) else it }
        assertEquals(Verdict.INCONCLUSIVE, judge(released).verdict)
    }

    @Test
    fun `the same leak is graded by whose data it is and who could see it`() {
        fun kind(events: List<TraceEvent>, scenario: Scenario = Scenario.AFTER_NEXT_LOAD) = judge(events, scenario).firstViolation?.kind
        val signedOut = clean.indexOf(read())
        assertEquals(ViolationKind.OTHER_USERS_DATA, kind(clean + write("A1")))
        assertEquals(ViolationKind.DATA_AFTER_SIGN_OUT, kind(clean.take(signedOut) + write("A1") + clean.drop(signedOut)))
        val sameUser = clean.map { if (it is SessionStarted) it.copy(user = "user-a") else it }
            .map { if (it is StateCommitted) it.copy(markers = it.markers - "user-b") else if (it is Checkpoint) it.copy(markers = it.markers - "user-b") else it }
        assertEquals(ViolationKind.OWN_OLDER_DATA, kind(sameUser + write("A1"), Scenario.SAME_USER_AFTER_LOAD))
    }

    @Test
    fun `a change when the old response arrives is blamed on it, a later one leaves the case open`() {
        val arrival = clean.indexOf(ResponseDelivered(2)) + 1
        val atOnce = clean.take(arrival) + write("B1", "user-b") + clean.drop(arrival)
        assertEquals(listOf(ViolationKind.STATE_DISTURBED), judge(atOnce).violations.map { it.kind })

        val end = clean.indexOf(WindowClosed(WindowKind.IDLE))
        val later = clean.take(end) + write("B1", "user-b") + clean.drop(end)
        assertEquals(Verdict.INCONCLUSIVE, judge(later).verdict)
        assertEquals(listOf(EvidenceGap.STATE_NOT_QUIET), judge(later).gaps)
    }

    @Test
    fun `the leak is reported, not the spinner that stopped just before it`() {
        val arrival = clean.indexOf(ResponseDelivered(2)) + 1
        val judgement = judge(clean.take(arrival) + write("user-b") + write("A1", "user-b") + clean.drop(arrival))
        assertEquals(listOf(ViolationKind.OTHER_USERS_DATA), judgement.violations.map { it.kind })
        assertEquals("A1", judgement.gravestViolation?.marker)
    }

    @Test
    fun `data left on display after sign-out is a violation with nobody signed in`() {
        val violation = judge(clean.map { if (it == read()) read("A0") else it }).firstViolation!!
        assertEquals(null, violation.activeSession)
        assertEquals(1, violation.ownerSession)
    }

    @Test
    fun `the same user's name is allowed in both of their sessions, their old response is not`() {
        fun returning(event: TraceEvent) = when (event) {
            is SessionStarted -> event.copy(user = "user-a")
            is StateCommitted -> event.copy(markers = event.markers.map { if (it == "user-b") "user-a" else it })
            is Checkpoint -> event.copy(markers = event.markers.map { if (it == "user-b") "user-a" else it })
            else -> event
        }
        val sameUser = clean.map(::returning)
        assertEquals(Verdict.PASS, judge(sameUser, Scenario.SAME_USER_AFTER_LOAD).verdict)
        assertEquals(Verdict.FAIL, judge(sameUser + write("A1", "user-a"), Scenario.SAME_USER_AFTER_LOAD).verdict)
    }

    @Test
    fun `unfinished work is inconclusive, wherever it is`() {
        val unfinished = listOf(
            clean.map { if (it == HandlerChecked(2, true)) HandlerChecked(2, false) else it },
            clean.map { if (it is WorkChecked) WorkChecked(1) else it },
            // A request nobody answered, and a check made before the answer arrived.
            listOf(clean.first(), RequestReceived(4, 1, "A2")) + clean.drop(1),
            clean.filter { it != HandlerChecked(2, true) }.flatMap {
                if (it == ResponseDelivered(2)) listOf(HandlerChecked(2, true), it) else listOf(it)
            },
        )
        for (events in unfinished) {
            assertEquals(listOf(EvidenceGap.WORK_NOT_FINISHED), judge(events).gaps)
            assertEquals(Verdict.INCONCLUSIVE, judge(events).verdict)
        }
    }

    @Test
    fun `clearing the state before sign-out is called does not count as sign-out`() {
        val early = clean.filterNot { it == write() }.flatMap { if (it is SignOutStarted) listOf(write(), it) else listOf(it) }
        assertEquals(listOf(EvidenceGap.SIGN_OUT_NOT_SEEN), judge(early).gaps)
    }

    @Test
    fun `a state the recorder missed is inconclusive`() {
        val judgement = judge(clean.map { if (it is Checkpoint) it.copy(matchesTrace = false) else it })
        assertEquals(listOf(EvidenceGap.TRACE_INCOMPLETE), judgement.gaps)
        assertEquals(Verdict.INCONCLUSIVE, judgement.verdict)
    }

    @Test
    fun `evidence for one scenario does not count for another`() {
        for (scenario in Scenario.entries - Scenario.AFTER_NEXT_LOAD - Scenario.SAME_USER_AFTER_LOAD) {
            assertEquals(scenario.name, Verdict.INCONCLUSIVE, judge(clean, scenario).verdict)
        }
    }

    @Test
    fun `an empty trace is inconclusive`() = assertEquals(Verdict.INCONCLUSIVE, judge(emptyList(), closed = false).verdict)

    private fun judge(
        events: List<TraceEvent>,
        scenario: Scenario = Scenario.AFTER_NEXT_LOAD,
        closed: Boolean = true,
        writes: Int = events.count { it is StateCommitted },
    ): Judgement = Judge.judge(
        Trace(scenario, DeliveryMode.SURVIVES_CANCELLATION, entries(events, writes).let { if (closed) it else it.dropLast(1) }),
    )

    /** Numbers the events and closes the recording. [writes] is what the state holder counted by itself. */
    private fun entries(events: List<TraceEvent>, writes: Int = events.count { it is StateCommitted }): List<TraceEntry> =
        (events + TraceEvent.RecordingClosed(writes)).mapIndexed { index, event -> TraceEntry(index + 1, event) }

    private val writesInClean get() = clean.count { it is StateCommitted }

    private fun write(vararg markers: String) = StateCommitted(markers.joinToString(), markers.toList(), changed = true)
    private fun read(vararg markers: String) = Checkpoint(markers.joinToString(), markers.toList(), matchesTrace = true)
}
