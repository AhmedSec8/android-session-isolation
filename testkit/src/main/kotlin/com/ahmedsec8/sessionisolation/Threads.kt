package com.ahmedsec8.sessionisolation

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.TestDispatcher
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Only bounds a hang in the app's own locking during a two-thread scenario. Reaching it can never produce a PASS. */
internal val REAL_TIME_LIMIT = 10.seconds

/** Yields until [condition] holds or [limit] has passed. The caller must check which of the two it was. */
internal fun waitFor(limit: Duration = REAL_TIME_LIMIT, condition: () -> Boolean) {
    val deadline = TimeSource.Monotonic.markNow() + limit
    while (!condition() && deadline.hasNotPassedNow()) Thread.yield()
}

/** True only if the JVM reports that this thread waits for a lock [owner] holds. A slow thread is not enough. */
internal fun Thread.waitsForLockOwnedBy(owner: Thread): Boolean =
    ManagementFactory.getThreadMXBean().getThreadInfo(identifier)?.lockOwnerId == owner.identifier

@Suppress("DEPRECATION") // Thread.threadId() needs JDK 19; this library targets 17.
private val Thread.identifier: Long get() = id

/** [virtual], and a count of what other threads than the one that drives the test have handed over to it. */
@OptIn(InternalCoroutinesApi::class) // Without Delay, a delay() in the app would take real time.
internal class VirtualTimeDispatcher(private val virtual: TestDispatcher) : CoroutineDispatcher(), Delay by virtual {
    private val driver = Thread.currentThread()
    private val count = AtomicInteger()

    val handedOver: Int get() = count.get()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        virtual.dispatch(context, block)
        if (Thread.currentThread() !== driver) count.incrementAndGet()
    }
}

/** Starts every task one virtual millisecond after it was handed over. */
@OptIn(InternalCoroutinesApi::class)
internal class BackgroundDispatcher(private val virtual: TestDispatcher) : CoroutineDispatcher(), Delay by virtual {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        virtual.invokeOnTimeout(1, block, context)
    }
}
