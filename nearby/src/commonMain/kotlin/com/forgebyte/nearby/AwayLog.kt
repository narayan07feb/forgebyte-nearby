package com.forgebyte.nearby

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What the host's app said about being in front, in order, each with the time it was said, until the room applies it.
 * [publish] runs on the caller's own thread, before any wait for the room lock. [read] is the room's clock: it never
 * passes the first change the room has not applied, so no room call sees a time after the app stopped. Each read
 * stores a new state object, so a publish that took its time before a read retries with a later time: the room time
 * never goes back. No lock: a read never holds up a publish.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class AwayLog(private val elapsed: () -> Long) {
    class Change(val away: Boolean, val at: Long)

    private class State(val away: Boolean, val log: List<Change>)

    private val state = AtomicReference(State(false, emptyList()))

    /** Adds a change at the caller's time; nothing when the app already said the same. */
    fun publish(away: Boolean) {
        while (true) {
            val s = state.load()
            if (s.away == away) return
            if (state.compareAndSet(s, State(away, s.log + Change(away, elapsed())))) return
        }
    }

    fun read(): Long {
        while (true) {
            val s = state.load()
            val e = elapsed()
            if (state.compareAndSet(s, State(s.away, s.log))) return s.log.firstOrNull()?.let { minOf(it.at, e) } ?: e
        }
    }

    /** True while a change waits for the room. */
    val pending: Boolean get() = state.load().log.isNotEmpty()

    /**
     * Applies each waiting change in order, the oldest first: [pin] sets the room's clock to the change's own time (null
     * after), and [step] runs the room's pause (away) or resume. A change leaves the log only after its step returned.
     */
    inline fun drain(pin: (Long?) -> Unit, step: (away: Boolean) -> Unit) {
        while (true) {
            val c = peek() ?: return
            pin(c.at)
            try {
                step(c.away)
            } finally {
                pin(null)
            }
            done(c)
        }
    }

    fun peek(): Change? = state.load().log.firstOrNull()

    fun done(change: Change) {
        while (true) {
            val s = state.load()
            if (s.log.firstOrNull() !== change) return
            if (state.compareAndSet(s, State(s.away, s.log.drop(1)))) return
        }
    }
}
