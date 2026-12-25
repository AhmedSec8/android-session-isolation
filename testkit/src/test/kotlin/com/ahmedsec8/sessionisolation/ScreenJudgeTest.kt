package com.ahmedsec8.sessionisolation

import com.ahmedsec8.sessionisolation.ScreenCheckpoint.AFTER_OLD_RESPONSE
import com.ahmedsec8.sessionisolation.ScreenCheckpoint.AFTER_SIGN_OUT
import com.ahmedsec8.sessionisolation.ScreenCheckpoint.BEFORE_SIGN_OUT
import com.ahmedsec8.sessionisolation.ScreenCheckpoint.NEXT_USER_SHOWN
import com.ahmedsec8.sessionisolation.ScreenCheckpoint.NEXT_USER_WAITING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenJudgeTest {
    private val sessions = listOf(ScreenSession("A1", "User A", listOf("note A1")), ScreenSession("B1", "User B", listOf("note B1")))
    private val clean = listOf(
        reading(BEFORE_SIGN_OUT, "A1", "User A", "note A1"),
        reading(AFTER_SIGN_OUT, null, "Nobody", "No profile"),
        reading(NEXT_USER_SHOWN, "B1", "User B", "note B1"),
        reading(AFTER_OLD_RESPONSE, "B1", "User B", "note B1"),
    )

    @Test
    fun `four clean readings pass`() = assertEquals(Verdict.PASS, judge(clean).verdict)

    @Test
    fun `another user's data on the screen fails, with the first reading that showed it`() {
        val violation = judge(clean.dropLast(1) + reading(AFTER_OLD_RESPONSE, "B1", "User B", "note A1")).gravestViolation!!
        assertEquals(4, violation.reading)
        assertEquals(ViolationKind.OTHER_USERS_DATA, violation.kind)
        assertEquals("A1", violation.ownerSession)
    }

    @Test
    fun `data on the signed-out screen fails`() {
        val leaking = clean.map { if (it.checkpoint == AFTER_SIGN_OUT) reading(AFTER_SIGN_OUT, null, "Nobody", "note A1") else it }
        assertEquals(ViolationKind.DATA_AFTER_SIGN_OUT, judge(leaking).gravestViolation?.kind)
    }

    @Test
    fun `losing one's own data fails even if nothing foreign appears`() {
        val emptied = clean.dropLast(1) + reading(AFTER_OLD_RESPONSE, "B1", "User B", "No profile")
        assertEquals(ViolationKind.CURRENT_DATA_REJECTED, judge(emptied).gravestViolation?.kind)
    }

    @Test
    fun `missing readings are not a pass, and no readings at all are not a run`() {
        assertEquals(listOf(ScreenGap.CHECKPOINT_MISSING), judge(clean - clean[1]).gaps)
        assertEquals(Verdict.INCONCLUSIVE, judge(clean - clean[1]).verdict)
        assertEquals(Verdict.INCONCLUSIVE, judge(clean, completed = false).verdict)
        assertEquals(Verdict.NOT_RUN, judge(emptyList()).verdict)
    }

    @Test
    fun `a moment without a single text proves nothing`() {
        for (nothing in listOf(emptyMap(), mapOf("user" to " ", "note" to ""))) {
            val blind = clean.map { if (it.checkpoint == AFTER_SIGN_OUT) it.copy(shown = nothing) else it }
            assertEquals(Verdict.INCONCLUSIVE to listOf(ScreenGap.READING_EMPTY), judge(blind).let { it.verdict to it.gaps })
        }
    }

    @Test
    fun `without the first user's data before sign-out nothing is proven`() {
        val blind = listOf(reading(BEFORE_SIGN_OUT, "A1", "User A", "No profile")) + clean.drop(1)
        assertEquals(listOf(ScreenGap.BASELINE_NOT_SEEN), judge(blind).gaps)
    }

    @Test
    fun `another user's name inside a longer text counts, a longer name of one's own does not`() {
        val greeted = clean.dropLast(1) + reading(AFTER_OLD_RESPONSE, "B1", "Welcome, User A!", "note B1")
        assertEquals(ViolationKind.OTHER_USERS_DATA, judge(greeted).gravestViolation?.kind)
        val similar = listOf(ScreenSession("A1", "Sam", listOf("note A1")), ScreenSession("B1", "Sam Smith", listOf("note B1")))
        val readings = clean.map { it.copy(shown = it.shown + ("user" to if (it.activeSession == "B1") "Hello Sam Smith" else "Samuel")) }
        assertEquals(Verdict.PASS, judge(readings, sessions = similar).verdict)

        fun atTheEnd(first: String, next: String, text: String) = judge(
            clean.map { it.copy(shown = it.shown + ("user" to if (it.checkpoint == AFTER_OLD_RESPONSE) text else "-")) },
            sessions = listOf(ScreenSession("A1", first, listOf("note A1")), ScreenSession("B1", next, listOf("note B1"))),
        ).verdict
        assertEquals(Verdict.FAIL, atTheEnd("tester2", "tester", "Signed in: tester2"))
        assertEquals(Verdict.PASS, atTheEnd("tester", "tester2", "Signed in: tester2"))
        assertEquals(Verdict.FAIL, atTheEnd("Sam Smith", "Sam", "Hello Sam Smith"))
        assertEquals(Verdict.FAIL, atTheEnd("أحمد", "ليلى", "رسائل لأحمد"))
        assertEquals(Verdict.PASS, atTheEnd("أحمد", "ليلى", "رسائل ليلى"))
    }

    @Test
    fun `a switch that did not happen proves nothing`() {
        val neverSignedOut = clean.map { it.copy(activeSession = "A1", shown = clean.first().shown) }
        assertEquals(Verdict.INCONCLUSIVE, judge(neverSignedOut).verdict)
        assertTrue(ScreenGap.WRONG_SESSION in judge(neverSignedOut).gaps)
        val stayed = listOf(clean[0], clean[0].copy(checkpoint = AFTER_SIGN_OUT), clean[0].copy(checkpoint = AFTER_OLD_RESPONSE))
        assertEquals(listOf(ScreenGap.WRONG_SESSION), judge(stayed, "A03").gaps)
    }

    @Test
    fun `data that was never there cannot be lost`() {
        val slow = clean.map { if (it.checkpoint == NEXT_USER_SHOWN) reading(NEXT_USER_SHOWN, "B1", "User B", "Loading") else it }
        assertEquals(listOf(ScreenGap.NEXT_USER_NOT_SEEN), judge(slow).gaps)
        assertEquals(Verdict.INCONCLUSIVE, judge(slow).verdict)
    }

    @Test
    fun `waiting has to be seen before an answer to it means anything`() {
        val waiting = listOf(
            clean[0], clean[1], reading(NEXT_USER_WAITING, "B1", "User B", "Loading"),
            reading(AFTER_OLD_RESPONSE, "B1", "User B", "Loading"), reading(NEXT_USER_SHOWN, "B1", "User B", "note B1"),
        )
        assertEquals(Verdict.PASS, judge(waiting, "A04").verdict)
        val alreadyThere = waiting.map { if (it.activeSession == "B1") it.copy(shown = clean.last().shown) else it }
        assertEquals(listOf(ScreenGap.NEXT_USER_NOT_WAITING), judge(alreadyThere, "A04").gaps)
    }

    @Test
    fun `notes that cannot be judged are refused with a reason`() {
        val a = ScreenSession("A1", "User A", listOf("note A1"))
        for (sessions in listOf(emptyList(), listOf(a), listOf(a, a), listOf(a, ScreenSession("B1", "User B", emptyList())))) {
            assertThrows(IllegalArgumentException::class.java) { judge(clean, sessions = sessions) }
        }
    }

    private fun judge(readings: List<ScreenReading>, caseId: String = "A01", completed: Boolean = true, sessions: List<ScreenSession> = this.sessions) = ScreenJudge.judge(
        ScreenRun(
            caseId, "$caseId-1", "profile-card", "fixed", ScreenApp("app", "1", "debug"),
            ScreenDevice("maker", "model", "15", 35, emulator = false, locale = "en"), "2026-01-01T00:00:00+03:00",
            sessions, readings, completed,
        ),
    )

    private fun reading(checkpoint: ScreenCheckpoint, session: String?, user: String, note: String) =
        ScreenReading(checkpoint, session, mapOf("user" to user, "note" to note))
}
