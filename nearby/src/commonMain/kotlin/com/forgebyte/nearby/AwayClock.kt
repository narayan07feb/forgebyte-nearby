package com.forgebyte.nearby

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The room's clock: [elapsed] less the time the host's app was away. [freeze] stops it at once, on the caller's own
 * thread, so no room call that runs later (one waiting for the room lock, the timer) can see a time after the app
 * stopped; [thaw] lets it run on from where it stood. Each read and each change, clock sample included, runs alone, so
 * the room time never goes back and never passes a freeze.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class AwayClock(private val elapsed: () -> Long) {
    private val busy = AtomicInt(0)
    private var frozenAt: Long? = null
    private var awayTotal = 0L
    private var freezeCount = 0

    // A few lines with no suspension and no wait inside: a spin is shorter than any lock.
    private inline fun <T> alone(block: () -> T): T {
        while (!busy.compareAndSet(0, 1)) Unit
        try {
            return block()
        } finally {
            busy.store(0)
        }
    }

    val frozen: Boolean get() = alone { frozenAt != null }

    /** How many times the clock was frozen: a pause the room has not seen yet, even one already thawed, shows here. */
    val freezes: Int get() = alone { freezeCount }

    fun freeze(): Unit = alone {
        if (frozenAt == null) {
            frozenAt = elapsed()
            freezeCount++
        }
    }

    fun thaw(): Unit = alone {
        frozenAt?.let { awayTotal += elapsed() - it }
        frozenAt = null
    }

    fun now(): Long = alone { (frozenAt ?: elapsed()) - awayTotal }
}
