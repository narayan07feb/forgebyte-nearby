package com.forgebyte.nearby

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What the host's app said about being in front, in order, each with the time it was recorded, until the room applies
 * it. [publish] runs on the caller's own thread, before any wait for the room lock; its time is the moment it is
 * recorded. [read] and [claim] give the room's time; each stores a new state object, so a publish that took its time
 * before them records again with a later time: room time never goes back, and a change is never recorded before a
 * time the room already used. A publish only retries while room calls read the clock, one at a time under the lock.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class AwayLog(private val elapsed: () -> Long) {
    class Change(val away: Boolean, val at: Long)

    private class State(val away: Boolean, val log: List<Change>)

    private val state = AtomicReference(State(false, emptyList()))

    /** Records a change at the caller's time; nothing when the app already said the same. */
    fun publish(away: Boolean) {
        while (true) {
            val s = state.load()
            if (s.away == away) return
            if (state.compareAndSet(s, State(away, s.log + Change(away, elapsed())))) return
        }
    }

    /** The room's time: the real time, but never past the first change the room has not applied. */
    fun read(): Long {
        while (true) {
            val s = state.load()
            val e = elapsed()
            if (state.compareAndSet(s, State(s.away, s.log))) return s.log.firstOrNull()?.let { minOf(it.at, e) } ?: e
        }
    }

    /** The real time for a room call, taken only while no change waits (null otherwise: apply those first). */
    fun claim(): Long? {
        while (true) {
            val s = state.load()
            if (s.log.isNotEmpty()) return null
            val e = elapsed()
            if (state.compareAndSet(s, State(s.away, s.log))) return e
        }
    }

    /** How many changes wait for the room. */
    val waiting: Int get() = state.load().log.size

    enum class Step { PAUSE, RESUME, CLOCK_AGAIN, CALL }

    /**
     * One room call after the changes that wait, as the host runs it under the room lock: each change in order at its
     * own time, then, after a resume, the turn clocks again, then the call, both at a time claimed while no change
     * waited. A change recorded meanwhile is applied first, for [rounds] rounds at most; past that (or with 0 rounds,
     * when leaving) the call runs at [read]'s time, given as null. [step] runs one room step at that time.
     */
    inline fun follow(rounds: Int, step: (at: Long?, what: Step) -> Unit) {
        var resumed = false
        repeat(rounds) {
            repeat(waiting) {
                val c = take() ?: return@repeat
                step(c.at, if (c.away) Step.PAUSE else Step.RESUME)
                resumed = !c.away
            }
            val t = claim() ?: return@repeat
            if (resumed) step(t, Step.CLOCK_AGAIN)
            step(t, Step.CALL)
            return
        }
        if (resumed) step(null, Step.CLOCK_AGAIN)
        step(null, Step.CALL)
    }

    /** Takes the oldest change off the log: it is applied once, even if its room step throws. */
    fun take(): Change? {
        while (true) {
            val s = state.load()
            val c = s.log.firstOrNull() ?: return null
            if (state.compareAndSet(s, State(s.away, s.log.drop(1)))) return c
        }
    }
}
