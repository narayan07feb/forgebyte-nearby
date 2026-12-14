package com.forgebyte.nearby

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The host's pauses and resumes reach the room in order and at the time the app said them (AL-1 to AL-9), however
 * late the room lock lets them in. [act] is what NearbyHost does under its lock: apply what waits, then the call.
 */
class AwayLogTest {
    private var t = 0L // the real time, moved by hand
    private val log = AwayLog { t }
    private var pinned: Long? = null
    private val w = Harness.WINDOW

    private fun harness(turnTimeoutMs: Long = 0) =
        Harness(FakeGame(), Harness.config(turnTimeoutMs = turnTimeoutMs), clock = { pinned ?: log.read() })

    private var onStep: (AwayLog.Step) -> Unit = {}

    private fun Harness<FakeState, FakeMove, FakeView>.act(call: Room<FakeState, FakeMove, FakeView>.() -> List<RoomOutput>): List<RoomOutput> {
        val out = mutableListOf<RoomOutput>()
        log.follow(rounds = 4) { at, what ->
            pinned = at
            try {
                onStep(what)
                out += when (what) {
                    AwayLog.Step.PAUSE -> room.pause()
                    AwayLog.Step.RESUME -> room.resume()
                    AwayLog.Step.CLOCK_AGAIN -> room.turnClockAgain()
                    AwayLog.Step.CALL -> room.call()
                }
            } finally {
                pinned = null
            }
        }
        return out
    }

    private fun Harness<FakeState, FakeMove, FakeView>.withA() = apply {
        hello("a"); room.onMessage("a", ClientMsg.Ready(true)); room.start(seed = 3) // seat 0 (the host) moves first
    }

    private fun List<RoomOutput>.turns() = to(HOST_CONN).filterIsInstance<HostMsg.View>().map { it.turn }
    private fun Harness<*, *, *>.kindOfA() = room.hostLobby.seats[1].kind

    @Test // AL-1: room time stands at a pause the room has not applied yet
    fun givenAPauseNotAppliedYet_whenTheRoomReadsTheClock_thenTimeStandsAtThePause() {
        t = 1_000; log.publish(away = true)
        t = 50_000
        assertEquals(1_000, log.read())
        log.publish(away = true) // the same again: no second change
        while (log.take() != null) Unit
        assertEquals(50_000, log.read())
        assertEquals(0, log.waiting)
    }

    @Test // AL-2: a publish that took its time before a read takes a new time: room time never goes back
    fun givenAReadBetweenAPublishTimeAndItsStore_whenThePublishLands_thenTheRoomTimeDoesNotGoBack() {
        var seen = -1L
        var once = true
        val log = AwayLog {
            val sample = t
            if (once) { once = false; t = 101; seen = log2read() }
            sample
        }
        log2 = log
        t = 99
        log.publish(away = true)
        assertEquals(101, seen)
        assertTrue(log.read() >= seen, "room time went back from $seen to ${log.read()}")
    }

    private var log2: AwayLog? = null
    private fun log2read() = log2!!.read()

    @Test // AL-3: a turn that ends after the stop is not played by a call that runs first
    fun givenTurnEndsAfterTheStop_whenAnotherCallRunsFirst_thenNoMoveAndTheTurnClockGoes() {
        val h = harness(turnTimeoutMs = 10_000).withA()
        val before = h.room.state
        t = 9_000; log.publish(away = true)
        t = 12_000
        val out = h.act { tick() }
        assertEquals(before, h.room.state, "the turn that ran out after the app stopped was played")
        assertNull(out.turns().last())
        t = 30_000; log.publish(away = false)
        assertEquals(TurnInfo(seat = 0, endsInMs = 1_000), h.act { tick() }.turns().last())
    }

    @Test // AL-4: a turn that ended before the stop is played when the pause is applied
    fun givenTurnEndedBeforeTheStop_whenThePauseIsApplied_thenTheMoveIsPlayedFirst() {
        val h = harness(turnTimeoutMs = 10_000).withA()
        val before = h.room.state
        t = 11_000; log.publish(away = true)
        t = 50_000
        h.act { tick() }
        assertNotEquals(before, h.room.state)
        assertTrue(h.room.isPaused)
    }

    @Test // AL-5: a resume that waits for the lock: the time since it counts, on the referee and on every screen
    fun givenAResumeThatWaitsForTheLock_whenApplied_thenTheTimeLeftIsFromTheResumeAndRunsOn() {
        val h = harness(turnTimeoutMs = 10_000).withA()
        t = 9_900; log.publish(away = true); h.act { tick() }
        t = 20_000; log.publish(away = false)
        val before = h.room.state
        t = 20_050
        val out = h.act { tick() }
        assertEquals(TurnInfo(seat = 0, endsInMs = 50), out.turns().last(), "the last view says the time left now")
        assertEquals(before, h.room.state)
        t = 20_100
        h.act { tick() }
        assertNotEquals(before, h.room.state, "the 100 ms left at the resume ran out and nothing was played")
    }

    @Test // AL-6: a quick pause and resume before the room sees either: the seat gets its fresh window from the resume
    fun givenJoinerAway_whenAQuickPauseAndResumeLandTogether_thenTheSeatGetsAFreshWindowFromTheResume() {
        val h = harness().withA()
        h.act { onDisconnect("a") }
        t = w - 100; log.publish(away = true)
        t = w + 50; log.publish(away = false)
        h.act { tick() }
        assertEquals(SeatKind.PLAYER, h.kindOfA(), "freed although 100 ms were left at the stop")
        t = 2 * w + 49; h.act { tick() }
        assertEquals(SeatKind.PLAYER, h.kindOfA(), "less than a fresh window from the resume")
        t = 2 * w + 50; h.act { tick() }
        assertEquals(SeatKind.BOT, h.kindOfA(), "more than a fresh window from the resume")
    }

    @Test // AL-7: a seat whose window ended before the stop is freed when the pause is applied, with no new window
    fun givenJoinerAway_whenTheWindowEndedBeforeTheStop_thenThePauseFreesTheSeat() {
        val h = harness().withA()
        h.act { onDisconnect("a") }
        t = w + 1; log.publish(away = true)
        t = 5 * w
        h.act { tick() }
        assertEquals(SeatKind.BOT, h.kindOfA())
    }

    @Test // AL-8: a join request keeps the time it had left at the stop
    fun givenJoinRequest_whenItsTimeEndsAfterTheStop_thenItWaitsAndKeepsTheTimeLeft() {
        val h = harness()
        h.act { onMessage("r", ClientMsg.Hello(PROTOCOL_VERSION, "fake", Harness.GAME_VERSION, "r", null, null, null)) }
        t = Harness.REQUEST_TIMEOUT - 1; log.publish(away = true)
        t = 10 * Harness.REQUEST_TIMEOUT; h.act { tick() }
        assertEquals(1, h.room.joinRequests.size, "timed out after the app stopped")
        log.publish(away = false)
        h.act { tick() }
        assertEquals(1, h.room.joinRequests.size)
        t += 1; h.act { tick() }
        assertEquals(0, h.room.joinRequests.size, "more than the time left")
    }

    @Test // AL-9: back in front and away again before the room sees it: the time in front counts
    fun givenPausedThenBackAndAwayAgain_whenAppliedTogether_thenTheTimeInFrontCounts() {
        val h = harness(turnTimeoutMs = 10_000).withA()
        t = 1_000; log.publish(away = true); h.act { tick() }
        t = 100_000; log.publish(away = false)
        t = 108_500; log.publish(away = true) // 9 000 ms were left at the resume: 500 ms are left now
        val before = h.room.state
        t = 200_000
        h.act { tick() }
        assertEquals(before, h.room.state)
        assertTrue(h.room.isPaused)
        t = 300_000; log.publish(away = false)
        assertEquals(TurnInfo(seat = 0, endsInMs = 500), h.act { tick() }.turns().last(), "the time in front was not counted")
    }

    @Test // AL-10: a resume recorded after the call found no change waiting: applied first, and the call runs after it
    fun givenAResumeRecordedWhileTheCallTakesItsTime_whenTheCallRuns_thenTheResumeComesFirst() {
        var hook = false
        var hookUsed = false
        val log = AwayLog {
            if (hook) { hook = false; hookUsed = true; t = 20_000; log3!!.publish(away = false); t = 20_100 }
            t
        }
        log3 = log
        val h = Harness(FakeGame(), Harness.config(turnTimeoutMs = 10_000), clock = { pinned ?: log.read() }).withA()
        t = 9_950; log.publish(away = true)
        fun act() = log.follow(rounds = 4) { at, what ->
            pinned = at
            try {
                when (what) {
                    AwayLog.Step.PAUSE -> h.room.pause()
                    AwayLog.Step.RESUME -> h.room.resume()
                    AwayLog.Step.CLOCK_AGAIN -> h.room.turnClockAgain()
                    AwayLog.Step.CALL -> { if (hookUsed) assertTrue(!h.room.isPaused, "the call ran before the resume recorded first"); h.room.tick() }
                }
            } finally {
                pinned = null
            }
        }
        act()
        val before = h.room.state
        hook = true // the next claim's clock read records a resume at 20 000
        t = 15_000
        act()
        assertNotEquals(before, h.room.state, "the 50 ms left after the resume ran out by the call's time and nothing was played")
    }

    private var log3: AwayLog? = null

    @Test // AL-11: a change recorded while another is applied is applied in the same call, before the call
    fun givenAResumeRecordedDuringThePause_whenTheCallRuns_thenBothAreAppliedFirst() {
        val h = harness(turnTimeoutMs = 10_000).withA()
        t = 1_000; log.publish(away = true)
        onStep = { if (it == AwayLog.Step.PAUSE) { t = 2_000; log.publish(away = false) } }
        var pausedAtCall = true
        h.act { pausedAtCall = isPaused; tick() }
        assertTrue(!pausedAtCall)
        assertEquals(0, log.waiting)
    }

    @Test // AL-12: a pause whose room step throws is not tried again and again: the next call runs
    fun givenAPauseStepThatThrows_whenTheNextCallRuns_thenItIsNotStuck() {
        val h = harness().withA()
        t = 1_000; log.publish(away = true)
        onStep = { if (it == AwayLog.Step.PAUSE) error("game bug") }
        assertTrue(runCatching { h.act { tick() } }.isFailure)
        onStep = {}
        h.act { tick() }
        assertEquals(0, log.waiting)
    }
}
