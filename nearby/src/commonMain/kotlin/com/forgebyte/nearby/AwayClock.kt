package com.forgebyte.nearby

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The room's clock: [elapsed] less the time the host's app was away. [freeze] stops it at once, on the caller's own
 * thread, so no room call that runs later (one waiting for the room lock, the timer) can see a time after the app
 * stopped; [thaw] lets it run on from where it stood. Each change and each read is one atomic step.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class AwayClock(private val elapsed: () -> Long) {
    private class State(val frozenAt: Long?, val awayTotal: Long)

    private val state = AtomicReference(State(null, 0))

    val frozen: Boolean get() = state.load().frozenAt != null

    fun freeze() {
        while (true) {
            val s = state.load()
            if (s.frozenAt != null || state.compareAndSet(s, State(elapsed(), s.awayTotal))) return
        }
    }

    fun thaw() {
        while (true) {
            val s = state.load()
            val at = s.frozenAt ?: return
            if (state.compareAndSet(s, State(null, s.awayTotal + elapsed() - at))) return
        }
    }

    fun now(): Long {
        while (true) {
            val s = state.load()
            val e = elapsed()
            // A freeze or thaw between the two reads: read again, so the time never passes a freeze that came first.
            if (state.load() === s) return (s.frozenAt ?: e) - s.awayTotal
        }
    }
}
