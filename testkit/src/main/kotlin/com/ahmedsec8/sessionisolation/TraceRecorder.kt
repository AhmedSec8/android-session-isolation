package com.ahmedsec8.sessionisolation

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Append-only event log. One lock orders state writes and session boundaries across threads. */
internal class TraceRecorder {
    private val lock = ReentrantLock()
    private val entries = mutableListOf<TraceEntry>()
    private val responseMarkers = mutableListOf<String>()
    private val userNames = mutableSetOf<String>()

    fun <T> atomically(block: () -> T): T = lock.withLock(block)

    fun record(event: TraceEvent): Unit = lock.withLock { entries += TraceEntry(entries.size + 1, event) }

    fun registerResponse(marker: String): Unit = lock.withLock { responseMarkers += marker }

    fun registerUser(name: String): Unit = lock.withLock { userNames += name }

    fun markersIn(text: String): List<String> =
        lock.withLock { (responseMarkers + userNames).filter { it in text } }

    fun snapshot(): List<TraceEntry> = lock.withLock { entries.toList() }
}
