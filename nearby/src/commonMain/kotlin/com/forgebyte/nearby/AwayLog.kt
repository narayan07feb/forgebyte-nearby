package com.forgebyte.nearby

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What the host's app said about being in front, in order, each with the time it was recorded, until the room applies
 * it. [publish] runs on the caller's own thread, before any wait for the room lock. A change's time is the clock
 * sample of the publish attempt that stored it: the sample comes before the store, and an attempt whose store fails
 * (the room read its time, or another [publish] or a [take] landed in between) samples again. [read] and [claim] give
 * the room's time and store a new state object for that reason: room time never goes back, and a change is never
 * recorded before a time the room already used.
 *
 * [follow] is how the host runs a room call; [now] and [live] are the room's two clocks while it does.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class AwayLog(private val elapsed: () -> Long) {
    class Change(val away: Boolean, val at: Long)

    /** One link of a stack of changes. */
    private class Node(val change: Change, val next: Node?)

    /**
     * The app's last word and the changes not taken yet, as a queue of two stacks, so adding and taking copy nothing:
     * [front] has the oldest on top, [back] the newest, and [front] is null only when the queue is empty.
     */
    private class State(val away: Boolean, val front: Node?, val back: Node?, val size: Int) {
        fun again() = State(away, front, back, size)
    }

    private val state = AtomicReference(State(false, null, null, 0))

    /** Records a change at the caller's time; nothing when the app already said the same. */
    fun publish(away: Boolean) {
        while (true) {
            val s = state.load()
            if (s.away == away) return
            val c = Change(away, elapsed())
            val next = if (s.front == null) State(away, Node(c, null), null, 1) else State(away, s.front, Node(c, s.back), s.size + 1)
            if (state.compareAndSet(s, next)) return
        }
    }

    /** The room's time: the real time, but never past the first change the room has not applied. */
    fun read(): Long {
        while (true) {
            val s = state.load()
            val e = elapsed()
            if (state.compareAndSet(s, s.again())) return s.front?.let { minOf(it.change.at, e) } ?: e
        }
    }

    /** The real time for a room call, taken only while no change waits (null otherwise: apply those first). */
    fun claim(): Long? {
        while (true) {
            val s = state.load()
            if (s.front != null) return null
            val e = elapsed()
            if (state.compareAndSet(s, s.again())) return e
        }
    }

    /** How many changes wait for the room. */
    val waiting: Int get() = state.load().size

    /**
     * How long the host's timer may sleep before room time [at]; null while a change waits (the next room call applies
     * it). Only advice, so it reads the clock without [read]'s new state object: that would make a pause recorded at
     * this moment sample again, maybe past a deadline it came before, with no room step that used the time.
     */
    fun until(at: Long): Long? = if (waiting > 0) null else at - elapsed()

    /** Takes the oldest change off the log: it is applied once, even if its room step throws. */
    fun take(): Change? {
        while (true) {
            val s = state.load()
            val first = s.front ?: return null
            var front = first.next
            var back = s.back
            if (front == null) {
                while (back != null) { // the newest is on top of [back]: turned over, the oldest is on top of [front]
                    front = Node(back.change, front)
                    back = back.next
                }
            }
            if (state.compareAndSet(s, State(s.away, front, back, s.size - 1))) return first.change
        }
    }

    // Under the room lock only: the time of the room step that runs, and whether what that step starts counts from it too.
    private var pinned: Long? = null
    private var pinnedAll = false

    /** The room's clock for what is due: the time of the room step that runs, else [read]. */
    fun now(): Long = pinned ?: read()

    /**
     * The room's clock for what a step starts or shows (a new turn's deadline, a countdown): [read], so a slow game
     * call inside a room call does not eat the new turn's time, and a resume applied late shows the time left now. In a
     * pause step it is the pause's own time: what the work due before the pause starts, starts there.
     */
    fun live(): Long = if (pinnedAll) now() else read()

    /**
     * One hold of the room lock: the changes that wait, in order, each through [change] at its own time, then [call]
     * at a time claimed while none waited. Returns false when [BATCH] changes went by and the call did not run: the
     * host lets go of the lock and comes again. So a call never runs ahead of a change already recorded, and no hold of
     * the lock applies more than [BATCH] changes.
     */
    fun follow(change: (away: Boolean) -> Unit, call: () -> Unit): Boolean {
        repeat(BATCH) {
            val t = claim()
            if (t != null) {
                pin(t, false, call)
                return true
            }
            take()?.let { c -> pin(c.at, c.away) { change(c.away) } }
        }
        return false
    }

    private inline fun pin(at: Long, all: Boolean, step: () -> Unit) {
        pinned = at
        pinnedAll = all
        try {
            step()
        } finally {
            pinned = null
            pinnedAll = false
        }
    }

    companion object {
        const val BATCH = 8
    }
}
