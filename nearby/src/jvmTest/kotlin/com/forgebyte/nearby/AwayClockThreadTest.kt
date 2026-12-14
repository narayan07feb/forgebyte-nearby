package com.forgebyte.nearby

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** AC-7: a read while a freeze has sampled the clock but not yet stored it waits, and never sees a later time. */
class AwayClockThreadTest {
    @Test
    fun givenAFreezeBetweenItsSampleAndItsStore_whenTheRoomReadsTheClock_thenItWaitsAndGetsTheFreezeTime() {
        val sampled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val away = AwayClock {
            if (Thread.currentThread().name == "freezer") {
                sampled.countDown()
                release.await(10, TimeUnit.SECONDS)
                99L
            } else {
                101L // the real time moved on while the freezer stalled
            }
        }
        val freezer = thread(name = "freezer") { away.freeze() }
        assertTrue(sampled.await(10, TimeUnit.SECONDS))
        var read = -1L
        val reader = thread { read = away.now() }
        reader.join(300)
        assertTrue(reader.isAlive, "the read did not wait for the freeze in progress (got $read)")
        release.countDown()
        freezer.join(10_000)
        reader.join(10_000)
        assertEquals(99L, read)
    }
}
