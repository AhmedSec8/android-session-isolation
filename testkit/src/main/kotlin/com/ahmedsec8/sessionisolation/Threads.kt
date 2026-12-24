package com.ahmedsec8.sessionisolation

import java.lang.management.ManagementFactory
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Only bounds a hang in the app's own locking during a two-thread scenario. Reaching it can never produce a PASS. */
internal val REAL_TIME_LIMIT = 10.seconds

/** Yields until [condition] holds or [REAL_TIME_LIMIT] has passed. The caller must check which of the two it was. */
internal fun waitFor(condition: () -> Boolean) {
    val deadline = TimeSource.Monotonic.markNow() + REAL_TIME_LIMIT
    while (!condition() && deadline.hasNotPassedNow()) Thread.yield()
}

/** True only if the JVM reports that this thread waits for a lock [owner] holds. A slow thread is not enough. */
internal fun Thread.waitsForLockOwnedBy(owner: Thread): Boolean =
    ManagementFactory.getThreadMXBean().getThreadInfo(identifier)?.lockOwnerId == owner.identifier

@Suppress("DEPRECATION") // Thread.threadId() needs JDK 19; this library targets 17.
private val Thread.identifier: Long get() = id
