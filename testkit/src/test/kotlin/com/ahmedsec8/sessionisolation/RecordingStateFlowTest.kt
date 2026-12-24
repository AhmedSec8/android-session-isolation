package com.ahmedsec8.sessionisolation

import com.ahmedsec8.sessionisolation.TraceEvent.CommitRejected
import com.ahmedsec8.sessionisolation.TraceEvent.StateCommitted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class RecordingStateFlowTest {
    private val recorder = TraceRecorder()
    private val flow = RecordingStateFlow(MutableStateFlow("start"), recorder, ::plain)

    private fun writes() = recorder.snapshot().map { it.event }.filterIsInstance<StateCommitted>().map { it.text }

    @Test
    fun `every way of writing is recorded`() = runTest {
        flow.value = "setter"
        flow.emit("emit")
        flow.tryEmit("tryEmit")
        flow.update { "update" }
        flow.getAndUpdate { "getAndUpdate" }
        flow.compareAndSet("getAndUpdate", "compareAndSet")

        assertEquals(
            listOf("start", "setter", "emit", "tryEmit", "update", "getAndUpdate", "compareAndSet"),
            writes(),
        )
    }

    @Test
    fun `a value replaced at once is recorded although a collector never sees it`() = runTest {
        val collected = mutableListOf<String>()
        val collector = launch { flow.toList(collected) }
        testScheduler.runCurrent()

        flow.value = "flash"
        flow.value = "after"
        testScheduler.runCurrent()
        collector.cancel()

        assertEquals(listOf("start", "after"), collected)
        assertEquals(listOf("start", "flash", "after"), writes())
    }

    @Test
    fun `a refused compare-and-set is not reported as a write`() {
        assertFalse(flow.compareAndSet("something else", "never"))

        assertEquals(listOf("start"), writes())
        assertTrue(recorder.snapshot().last().event is CommitRejected)
        assertEquals("start", flow.value)
    }

    @Test
    fun `the recorded order is the real write order under contention`() {
        val counter = RecordingStateFlow(MutableStateFlow(0), TraceRecorder().also { contended = it }, ::plain)
        List(4) { thread { repeat(500) { counter.update { it + 1 } } } }.forEach(Thread::join)

        val seen = contended.snapshot().map { it.event }.filterIsInstance<StateCommitted>().map { it.text.toInt() }
        assertEquals((0..2000).toList(), seen)
    }

    @Test
    fun `the count underneath agrees with the recorder, and does not depend on it`() = runTest {
        val counted = CountedStateFlow(MutableStateFlow("start"))
        val recorded = RecordingStateFlow(counted, recorder, ::plain)
        val before = writes().size
        recorded.value = "a"
        recorded.emit("b")
        recorded.update { "c" }
        recorded.compareAndSet("something else", "refused")
        assertEquals(4, counted.writes)
        assertEquals(before + 3, writes().size)

        counted.value = "past the recorder"
        assertEquals(5, counted.writes)
        assertEquals(before + 3, writes().size)
    }

    @Test
    fun `a write that looks the same is recorded, but not as a change`() {
        val rendered = RecordingStateFlow(MutableStateFlow("a:1"), recorder) { Shown(it.substringBefore(':'), null, null) }
        rendered.value = "a:2"
        rendered.compareAndSet("a:2", "b:3")
        val changes = recorder.snapshot().map { it.event }.filterIsInstance<StateCommitted>().takeLast(2).map { it.text to it.changed }
        assertEquals(listOf("a" to false, "b" to true), changes)
    }

    private fun plain(value: Any) = Shown("$value", waiting = null, error = null)

    private lateinit var contended: TraceRecorder
}
