package com.forgebyte.nearby

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What the host's app said about being in front, in order, each with the time it was recorded, until the room applies
 * it. [publish] runs on the caller's own thread, before any wait for the room lock. A change's time is the clock
 * sample of the publish attempt that stored it: the sample comes before the store, and an attempt whose store fails
 * (the room read its time, or another [publish] or a [take] landed in between) samples again. [live] and [claim] give
 * the room's time and store a new state object for that reason: room time never goes back, and a change is never
 * recorded before a time the room already used.
 *
 * [follow] is how the host runs a room call; [now] and [live] are the room's two clocks while it does.
 * Known limit: no test puts a [publish] between [take]'s read and its store (there is no seam for it).
 */
@OptIn(ExperimentalAtomicApi::class)
internal class AwayLog(private val elapsed: () -> Long) {
    class Change(val away: Boolean, val at: Long)

    /** One link of a stack of changes. */
    private class Node(val change: Change, val next: Node?)

    /**
     * The app's last word and the changes not taken yet, as a queue of two stacks, so adding and taking copy nothing:
     * [front] has the oldest on top, [back] the newest, and [front] is null only when the queue is empty. [since] is
     * the time of the last pause, [gone] all the time between each earlier pause and its resume.
     */
    private class State(val away: Boolean, val front: Node?, val back: Node?, val size: Int, val since: Long, val gone: Long) {
        fun again() = State(away, front, back, size, since, gone)
    }

    private val state = AtomicReference(State(false, null, null, 0, 0, 0))

    /** Records a change at the caller's time; nothing when the app already said the same. */
    fun publish(away: Boolean) {
        while (true) {
            val s = state.load()
            if (s.away == away) return
            val c = Change(away, elapsed())
            val since = if (away) c.at else s.since
            val gone = if (away) s.gone else s.gone + c.at - s.since
            val next = if (s.front == null) State(away, Node(c, null), null, 1, since, gone) else State(away, s.front, Node(c, s.back), s.size + 1, since, gone)
            if (state.compareAndSet(s, next)) return
        }
    }

    /**
     * The room's clock for what a step starts or shows (a new turn's deadline, a countdown): the real time less the
     * away time the room has not applied yet. The room moves its clocks on by each pause's length when it applies the
     * resume, so a turn that starts now ends a full turn time from now, also when a pause or a resume was recorded
     * while a slow game call ran. While the app is away it stands at the pause.
     */
    fun live(): Long {
        while (true) {
            val s = state.load()
            val e = elapsed()
            if (state.compareAndSet(s, s.again())) return e - (s.gone + (if (s.away) e - s.since else 0L) - applied)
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
     * it). Only advice, so it reads the clock without [live]'s new state object: that would make a pause recorded at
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
            if (state.compareAndSet(s, State(s.away, front, back, s.size - 1, s.since, s.gone))) return first.change
        }
    }

    // Under the room lock only: the time of the room step that runs, the last pause the room got, and the away time
    // the room has applied (each pause's length, added when its resume goes to the room).
    private var pinned: Long? = null
    private var awaySince = 0L
    private var applied = 0L

    /** The room's clock for what is due: the time of the room step that runs, else [live]. */
    fun now(): Long = pinned ?: live()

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
                pin(t, call)
                return true
            }
            take()?.let { c ->
                if (c.away) awaySince = c.at else applied += c.at - awaySince
                pin(c.at) { change(c.away) }
            }
        }
        return false
    }

    private inline fun pin(at: Long, step: () -> Unit) {
        pinned = at
        try {
            step()
        } finally {
            pinned = null
        }
    }

    companion object {
        const val BATCH = 8
    }
}
