package com.forgebyte.nearby

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The host's pauses and resumes reach the room in order and at the time the app said them (AL-1 to AL-25), however
 * late the room lock lets them in. [act] is what NearbyHost does: lock holds, one after the other, until the call ran.
 * Known limit: no test puts a publish between take()'s read and its store (there is no seam for it).
 */
class AwayLogTest {
    private var t = 0L // the real time, moved by hand
    private val log = AwayLog { t }
    private val w = Harness.WINDOW

    /** A room on [log]'s two clocks, as NearbyHost makes it. */
    private fun <S, M, V> harness(game: NearbyGame<S, M, V>, turnTimeoutMs: Long = 0, botDelayMs: Long = 0, log: AwayLog = this.log): Harness<S, M, V> =
        Harness(game, Harness.config(botDelayMs = botDelayMs, turnTimeoutMs = turnTimeoutMs), clock = log::now)
            .also { it.room.liveClock = log::live }

    private fun harness(turnTimeoutMs: Long = 0): Harness<FakeState, FakeMove, FakeView> = harness(FakeGame(), turnTimeoutMs)

    private var onChange: (away: Boolean) -> Unit = {} // runs before each pause or resume reaches the room

    /** One hold of the room lock, as NearbyHost.hold: false when the call did not run yet. */
    private fun <S, M, V> Harness<S, M, V>.hold(log: AwayLog, out: MutableList<RoomOutput>, call: Room<S, M, V>.() -> List<RoomOutput>): Boolean =
        log.follow({ away -> onChange(away); out += if (away) room.pauseKept() else room.resume() }) { out += room.call() }

    private fun <S, M, V> Harness<S, M, V>.act(log: AwayLog = this@AwayLogTest.log, call: Room<S, M, V>.() -> List<RoomOutput>): List<RoomOutput> {
        val out = mutableListOf<RoomOutput>()
        while (!hold(log, out, call)) Unit
        return out
    }

    private fun Harness<FakeState, FakeMove, FakeView>.withA() = apply {
        hello("a"); room.onMessage("a", ClientMsg.Ready(true)); room.start(seed = 3) // seat 0 (the host) moves first
    }

    private fun List<RoomOutput>.turns() = to(HOST_CONN).filterIsInstance<HostMsg.View>().map { it.turn }
    private fun Harness<*, *, *>.kindOfA() = room.hostLobby.seats[1].kind

    @Test // AL-1: room time stands at a pause the room has not applied yet, and runs on from a resume
    fun givenAPauseNotAppliedYet_whenTheRoomReadsTheClock_thenTimeStandsAtThePause() {
        t = 1_000; log.publish(away = true)
        t = 50_000
        assertEquals(1_000L, log.live())
        log.publish(away = true) // the same again: no second change
        assertEquals(1, log.waiting)
        log.publish(away = false)
        t = 50_300
        assertEquals(1_300L, log.live(), "the 49 000 ms away, which the room has not applied, must not count")
    }

    @Test // AL-2: a publish that took its time before a read takes a new time: room time never goes back
    fun givenAReadBetweenAPublishTimeAndItsStore_whenThePublishLands_thenTheRoomTimeDoesNotGoBack() {
        var seen = -1L
        var once = true
        val log = AwayLog {
            val sample = t
            if (once) { once = false; t = 101; seen = log2!!.live() }
            sample
        }
        log2 = log
        t = 99
        log.publish(away = true)
        assertEquals(101, seen)
        assertTrue(log.live() >= seen, "room time went back from $seen to ${log.live()}")
    }

    private var log2: AwayLog? = null

    @Test // AL-23: the same for a call's claimed time: a publish that took its time before the claim takes a new one
    fun givenAClaimBetweenAPublishTimeAndItsStore_whenThePublishLands_thenItIsNotBeforeTheClaimedTime() {
        var claimed: Long? = null
        var once = true
        val log = AwayLog {
            val sample = t
            if (once) { once = false; t = 101; claimed = log2!!.claim() }
            sample
        }
        log2 = log
        t = 99
        log.publish(away = true)
        assertEquals(101L, claimed)
        assertEquals(101L, log.take()!!.at, "the pause was recorded before a time a room call already took")
    }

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
        t = 100_000; log.publish(away = false) // with no resume waiting, the next turn began at the pause, not when the room applied it
        assertEquals(TurnInfo(seat = 1, endsInMs = 10_000), h.act { tick() }.turns().last())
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
        val h = harness(FakeGame(), turnTimeoutMs = 10_000, log = log).withA()
        t = 9_950; log.publish(away = true)
        fun tickOnce() = h.act(log) { if (hookUsed) assertFalse(isPaused, "the call ran before the resume recorded first"); tick() }
        tickOnce()
        val before = h.room.state
        hook = true // the next claim's clock read records a resume at 20 000
        t = 15_000
        tickOnce()
        assertNotEquals(before, h.room.state, "the 50 ms left after the resume ran out by the call's time and nothing was played")
    }

    private var log3: AwayLog? = null

    @Test // AL-11: a change recorded while another is applied is applied in the same call, before the call
    fun givenAResumeRecordedDuringThePause_whenTheCallRuns_thenBothAreAppliedFirst() {
        val h = harness(turnTimeoutMs = 10_000).withA()
        t = 1_000; log.publish(away = true)
        onChange = { if (it) { t = 2_000; log.publish(away = false) } }
        var pausedAtCall = true
        h.act { pausedAtCall = isPaused; tick() }
        assertFalse(pausedAtCall)
        assertEquals(0, log.waiting)
    }

    @Test // AL-12: a pause whose room step throws is taken once: no later call tries it again
    fun givenAPauseStepThatThrows_whenTheNextCallRuns_thenThePauseIsNotTriedAgain() {
        val h = harness().withA()
        var tries = 0
        t = 1_000; log.publish(away = true)
        onChange = { if (it) { tries++; error("game bug") } } // stays armed: a second try would throw again
        assertTrue(runCatching { h.act { tick() } }.isFailure)
        t = 2_000
        h.act { tick() }
        assertEquals(1, tries)
        assertEquals(0, log.waiting)
    }

    @Test // AL-13: a game call that throws in the work due before a pause does not lose the pause
    fun givenTheDueWorkOfAPauseThrows_whenLaterCallsRun_thenTheRoomIsPausedAndNothingIsPlayedUntilTheResume() {
        var bug = false
        val game = object : FakeGame() {
            override fun botMove(state: FakeState, seat: Int): FakeMove? = if (bug) error("game bug") else super.botMove(state, seat)
        }
        val h = harness(game, turnTimeoutMs = 10_000).withA()
        val before = h.room.state
        bug = true
        t = 11_000; log.publish(away = true) // the turn ran out at 10 000: the pause plays it first, and the game throws
        t = 50_000
        assertTrue(runCatching { h.act { tick() } }.isFailure)
        assertTrue(h.room.isPaused, "the pause was lost with the error")
        assertEquals(0, log.waiting)
        t = 55_000
        h.act { tick() } // still armed: a room that was not paused would ask the game again and throw
        assertEquals(before, h.room.state)
        bug = false
        t = 60_000; log.publish(away = false)
        h.act { tick() }
        assertNotEquals(before, h.room.state, "the turn that ran out before the stop was not played after the resume")
    }

    @Test // AL-14: a change recorded during every step: the call runs only in a lock hold where none waits
    fun givenAChangeRecordedDuringEveryStep_whenACallComes_thenItDoesNotRunAheadOfAny() {
        val h = harness().withA()
        var calls = 0
        var storm = true
        t = 1_000; log.publish(away = true)
        onChange = { away -> if (storm) { t += 10; log.publish(!away) } }
        assertFalse(h.hold(log, mutableListOf()) { calls++; tick() })
        assertEquals(0, calls, "the call ran ahead of a change already recorded")
        assertEquals(1, log.waiting)
        storm = false
        h.act { calls++; assertEquals(0, log.waiting); assertTrue(isPaused, "not the state the app said last"); tick() }
        assertEquals(1, calls)
    }

    @Test // AL-15: a long backlog goes to the room a bounded batch per lock hold, in order
    fun givenMoreChangesThanOneHoldApplies_whenACallComes_thenEachHoldAppliesABoundedBatchInOrder() {
        val h = harness().withA()
        val n = AwayLog.BATCH + 3
        repeat(n) { t += 10; log.publish(away = it % 2 == 0) }
        val seen = mutableListOf<Boolean>()
        onChange = { seen += it }
        var calls = 0
        assertFalse(h.hold(log, mutableListOf()) { calls++; tick() })
        assertEquals(AwayLog.BATCH, seen.size)
        assertEquals(3, log.waiting)
        assertEquals(0, calls)
        h.act { calls++; tick() }
        assertEquals(List(n) { it % 2 == 0 }, seen)
        assertEquals(1, calls)
    }

    @Test // AL-16: changes added between takes still come out oldest first
    fun givenChangesAddedBetweenTakes_whenTaken_thenOldestFirst() {
        t = 1; log.publish(away = true)
        t = 2; log.publish(away = false)
        assertEquals(1L, log.take()!!.at)
        t = 3; log.publish(away = true)
        t = 4; log.publish(away = false)
        assertEquals(listOf(2L, 3L, 4L), List(3) { log.take()!!.at })
        assertNull(log.take())
        assertEquals(0, log.waiting)
    }

    @Test // AL-17: a game call slower than the turn time does not eat the turn it starts
    fun givenNewGameSlowerThanTheTurnTime_whenTheGameStarts_thenTheFirstTurnGetsItsFullTimeFromThen() {
        val slow = object : FakeGame() {
            override fun newGame(seats: Int, seed: Long): FakeState {
                t += 15_000
                return super.newGame(seats, seed)
            }
        }
        val h = harness(slow, turnTimeoutMs = 10_000)
        h.hello("a"); h.room.onMessage("a", ClientMsg.Ready(true))
        t = 1_000
        val out = h.act { start(seed = 3) } // the call takes its time at 1 000; the game is ready at 16 000
        assertEquals(TurnInfo(seat = 0, endsInMs = 10_000), out.turns().last())
        val before = h.room.state
        t = 25_999; h.act { tick() }
        assertEquals(before, h.room.state, "the first turn was played before its time ran out")
        t = 26_000; h.act { tick() }
        assertNotEquals(before, h.room.state)
    }

    @Test // AL-18: after a resume applied late, a call still does its due work once, then the caller's move
    fun givenABotMoveAndATurnDeadlineBothOverdueAfterALateResume_whenTheSeatMoves_thenOneDueMoveThenItsOwnMove() {
        val h = (1L..500L).firstNotNullOf { seed -> // seats: 0 host, 1 joiner "a", 2 bot; the host must hold an even card
            harness(SnapGame(), turnTimeoutMs = 10_000, botDelayMs = 1_000).takeIf {
                it.hello("a"); it.room.onMessage("a", ClientMsg.Ready(true)); it.room.addBot(); it.room.start(seed)
                it.room.state!!.hands[0].any(SnapGame::even)
            }
        }
        t = 1_000
        h.act { hostMove(SnapMove.Play(state!!.hands[0].first(SnapGame::even))) } // a's turn until 11 000; the bot snaps at 2 000
        t = 1_500; log.publish(away = true); h.act { tick() }
        t = 50_000; log.publish(away = false) // the snap is due at 50 500, a's turn ends at 59 500
        t = 60_000
        val card = h.room.state!!.hands[1].last() // the timer would play a's first card
        val out = h.act { onMessage("a", ClientMsg.Move(NearbyProtocol.json.encodeToJsonElement(SnapMove.serializer(), SnapMove.Play(card)))) }
        assertEquals(listOf(0, 0, 1), h.room.state!!.snaps, "the bot's snap was due first")
        assertEquals(card, h.room.state!!.pile.last(), "the timer played for the seat before its own move")
        assertTrue(out.to("a").none { it is HostMsg.MoveRejected })
    }

    @Test // AL-19: the timer's sleep question does not move a pause that took its time just before
    fun givenTheTimerAsksHowLongToSleepBetweenAPauseTimeAndItsStore_whenThePauseLands_thenItKeepsItsTime() {
        var once = true
        var wait: Long? = null
        val log = AwayLog {
            val sample = t
            if (once) { once = false; t = 10_001; wait = log2!!.until(10_000) }
            sample
        }
        log2 = log
        t = 9_999 // just before a deadline at 10 000
        log.publish(away = true)
        assertEquals(-1L, wait)
        assertNull(log.until(20_000), "a change waits: the next room call applies it")
        assertEquals(9_999L, log.take()!!.at, "the pause moved past the deadline it came before")
    }

    @Test // AL-20: a countdown sent while a later pause waits says the time left at that pause, not now
    fun givenAResumeAndALaterPauseBothWaiting_whenApplied_thenTheCountdownIsTheTimeLeftAtThePauseThenNone() {
        val h = harness(turnTimeoutMs = 10_000).withA()
        t = 1_000; log.publish(away = true); h.act { tick() }
        t = 100_000; log.publish(away = false)
        t = 108_500; log.publish(away = true)
        t = 200_000
        val turns = h.act { tick() }.turns()
        assertEquals(listOf(TurnInfo(seat = 0, endsInMs = 500), null), turns, "the resume's countdown, then the pause's stop")
    }

    @Test // AL-21: a pause and a resume recorded while a slow game call runs do not eat the turn that call starts
    fun givenAPauseAndAResumeRecordedInsideASlowNewGame_whenTheyReachTheRoom_thenTheFirstTurnHasItsFullTime() {
        val slow = object : FakeGame() {
            override fun newGame(seats: Int, seed: Long): FakeState {
                t = 5_000; log.publish(away = true)
                t = 8_000; log.publish(away = false)
                t = 21_000
                return super.newGame(seats, seed)
            }
        }
        val h = harness(slow, turnTimeoutMs = 10_000)
        h.hello("a"); h.room.onMessage("a", ClientMsg.Ready(true))
        t = 1_000
        h.act { start(seed = 3) } // the turn starts at 21 000
        val before = h.room.state
        assertEquals(TurnInfo(seat = 0, endsInMs = 10_000), h.act { tick() }.turns().last())
        t = 30_999; h.act { tick() }
        assertEquals(before, h.room.state, "the first turn was played before its time ran out")
        t = 31_000; h.act { tick() }
        assertNotEquals(before, h.room.state)
    }

    @Test // AL-22: a turn that starts while paused, after a resume the room has not got yet, has its full time from then
    fun givenRoomPaused_whenAResumeIsRecordedInsideTheSlowMoveThatStartsATurn_thenTheTurnHasItsFullTime() {
        var during: () -> Unit = {}
        val game = object : FakeGame() {
            override fun apply(state: FakeState, seat: Int, move: FakeMove): Result<FakeState> {
                val d = during
                during = {}
                d()
                return super.apply(state, seat, move)
            }
        }
        val h = harness(game, turnTimeoutMs = 10_000).withA()
        t = 1_000; h.act { hostMove(FakeMove(state!!.hands[0].first())) } // seat 1's turn
        t = 2_000; log.publish(away = true); h.act { tick() }
        t = 20_000
        during = { t = 30_000; log.publish(away = false); t = 40_000 }
        h.act { onMessage("a", move(state!!.hands[1].first())) } // seat 0's turn starts at 40 000, after the resume
        val before = h.room.state
        assertEquals(TurnInfo(seat = 0, endsInMs = 10_000), h.act { tick() }.turns().last())
        t = 49_999; h.act { tick() }
        assertEquals(before, h.room.state, "the turn lost the time between the resume and its start")
        t = 50_000; h.act { tick() }
        assertNotEquals(before, h.room.state)
    }

    @Test // AL-25: a turn started by a pause's due work while a resume already waits has its full time from now
    fun givenAResumeAlreadyWaiting_whenThePausesDueWorkStartsATurn_thenTheTurnHasItsFullTime() {
        val h = harness(turnTimeoutMs = 10_000).withA()
        t = 11_000; log.publish(away = true) // seat 0's turn ran out at 10 000: the pause plays it first
        t = 12_000; log.publish(away = false)
        t = 50_000
        assertEquals(TurnInfo(seat = 1, endsInMs = 10_000), h.act { tick() }.turns().last())
        val before = h.room.state
        t = 59_999; h.act { tick() }
        assertEquals(before, h.room.state, "seat 1's turn was played before its time ran out")
        t = 60_000; h.act { tick() }
        assertNotEquals(before, h.room.state)
    }

    @Test // AL-24: a closed room stays as it is: the host's pause does not mark it paused
    fun givenRoomClosed_whenTheHostsPauseReachesIt_thenItIsNotPaused() {
        val h = harness().withA()
        h.room.hostLeave()
        h.room.pauseKept()
        assertFalse(h.room.isPaused)
    }
}
