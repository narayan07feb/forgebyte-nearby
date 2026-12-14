package com.forgebyte.nearby

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The host's room clock stops at the pause call itself (AC-1 to AC-6): no room call that runs after it, one that
 * waited for the room lock included, sees a time after the app stopped.
 */
class AwayClockTest {
    private var e = 0L
    private val away = AwayClock { e }

    // The room as the host drives it: every room call reads the away clock (NearbyHost passes it as the room's clock).
    private val h = Harness(FakeGame())
    private fun at(ms: Long) { e = ms; h.now = away.now() }
    private val w = Harness.WINDOW

    @Test // AC-1
    fun givenFrozen_whenTimePasses_thenTheClockStandsAndThenRunsOnFromThere() {
        e = 1_000
        away.freeze()
        e = 50_000
        assertEquals(1_000, away.now())
        away.thaw()
        assertEquals(1_000, away.now())
        e = 50_400
        assertEquals(1_400, away.now())
        assertFalse(away.frozen)
    }

    @Test // AC-2
    fun givenFrozenTwice_whenThawed_thenTheFirstFreezeCounts() {
        e = 1_000; away.freeze()
        e = 2_000; away.freeze()
        assertTrue(away.frozen)
        e = 5_000; away.thaw()
        assertEquals(1_000, away.now())
    }

    @Test // AC-3
    fun givenNotFrozen_whenThawed_thenNothingChanges() {
        e = 3_000
        away.thaw()
        assertEquals(3_000, away.now())
    }

    @Test // AC-4: a held seat whose window ends after the stop is not freed by a call that ran meanwhile
    fun givenJoinerAway_whenTheWindowEndsAfterTheAppStopped_thenTheSeatWaitsAndGetsAFreshWindow() {
        h.hello("a"); h.room.onMessage("a", ClientMsg.Ready(true)); h.room.start(seed = 3)
        h.room.onDisconnect("a")
        e = w - 1; away.freeze()
        at(w + 500)
        h.room.tick() // a call that took the room lock before the pause did
        assertEquals(SeatKind.PLAYER, h.room.hostLobby.seats[1].kind, "freed after the app stopped")
        h.room.pause()
        at(10 * w); away.thaw(); at(10 * w)
        h.room.resume()
        // The fresh window starts at the room time of the stop (w - 1), so it ends at room time 2w - 1 = real 11w.
        at(11 * w - 1)
        h.room.tick()
        assertEquals(SeatKind.PLAYER, h.room.hostLobby.seats[1].kind, "less than a fresh full window")
        at(11 * w)
        h.room.tick()
        assertEquals(SeatKind.BOT, h.room.hostLobby.seats[1].kind, "more than a fresh full window")
    }

    @Test // AC-5: a window that ended before the stop is played when the pause lands, with no new window
    fun givenJoinerAway_whenTheWindowEndedBeforeTheAppStopped_thenThePauseFreesTheSeat() {
        h.hello("a"); h.room.onMessage("a", ClientMsg.Ready(true)); h.room.start(seed = 3)
        h.room.onDisconnect("a")
        e = w + 1; away.freeze()
        at(5 * w)
        h.room.pause()
        assertEquals(SeatKind.BOT, h.room.hostLobby.seats[1].kind)
    }

    @Test // AC-6: a join request that times out after the stop keeps the time it had left
    fun givenJoinRequest_whenItsTimeEndsAfterTheAppStopped_thenItWaitsAndKeepsTheTimeLeft() {
        h.request("r")
        e = Harness.REQUEST_TIMEOUT - 1; away.freeze()
        at(10 * Harness.REQUEST_TIMEOUT)
        h.room.tick()
        h.room.pause()
        assertEquals(1, h.room.joinRequests.size, "timed out after the app stopped")
        at(20 * Harness.REQUEST_TIMEOUT); away.thaw(); at(20 * Harness.REQUEST_TIMEOUT)
        h.room.resume()
        at(20 * Harness.REQUEST_TIMEOUT); h.room.tick()
        assertEquals(1, h.room.joinRequests.size)
        at(20 * Harness.REQUEST_TIMEOUT + 1); h.room.tick()
        assertEquals(0, h.room.joinRequests.size, "more than the time left")
    }
}
