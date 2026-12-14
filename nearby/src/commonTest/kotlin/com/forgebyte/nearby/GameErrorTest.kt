package com.forgebyte.nearby

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The game throws after a move is already applied, in any of the calls that follow it. The next tick finishes that move's
 * update: the next bot is planned, every player sees the move, and it is not played twice.
 */
class GameErrorTest {
    /** Throws once in the [throwAt]-th call counted from [arm]. */
    private class Fragile : FakeGame(cardsEach = 4) {
        private var left = 0
        var thrown = 0
        var keepsTurn = false // a move leaves the turn where it is, as a draw does in many games

        fun arm(throwAt: Int) { left = throwAt }

        private fun call(name: String) {
            if (left > 0 && --left == 0) { thrown++; error(name) }
        }

        override fun apply(state: FakeState, seat: Int, move: FakeMove) =
            super.apply(state, seat, move).map { if (keepsTurn) it.copy(turn = state.turn) else it }

        override fun viewFor(state: FakeState, seat: Int) = super.viewFor(state, seat).also { call("viewFor") }
        override fun isOver(state: FakeState) = super.isOver(state).also { call("isOver") }
        override fun currentSeat(state: FakeState, seatCount: Int) = state.turn.also { call("currentSeat") }
        override fun nextBotMove(state: FakeState, botSeats: Set<Int>, seatCount: Int) =
            (if (state.turn in botSeats && !super.isOver(state)) BotMove(state.turn, FakeMove(state.hands[state.turn].first())) else null)
                .also { call("nextBotMove") }
    }

    private fun List<RoomOutput>.pile(conn: String) = to(conn).filterIsInstance<HostMsg.View>().last().view.let {
        NearbyProtocol.json.decodeFromJsonElement(FakeView.serializer(), it).pile
    }

    /** Host, joiner "a" and two bots; the host, then "a" have played, so bot 2's move is next. Returns its table. */
    private fun table(game: Fragile, botDelayMs: Long, turnTimeoutMs: Long): Harness<FakeState, FakeMove, FakeView> {
        val h = Harness(game, Harness.config(botDelayMs = botDelayMs, turnTimeoutMs = turnTimeoutMs))
        h.hello("a"); h.room.onMessage("a", ClientMsg.Ready(true)); h.room.addBot(); h.room.addBot()
        h.room.start(seed = 3)
        h.room.hostMove(FakeMove(h.room.state!!.hands[0].first()))
        return h
    }

    private fun Harness<FakeState, FakeMove, FakeView>.aPlays() = room.onMessage(
        "a", ClientMsg.Move(NearbyProtocol.json.encodeToJsonElement(FakeMove.serializer(), FakeMove(room.state!!.hands[1].first())), null),
    )

    @Test
    fun givenPacedBots_whenAnyGameCallAfterABotsMoveThrows_thenTheNextTickShowsItOnceAndTheNextBotPlays() {
        for (timeout in listOf(0L, 10_000L)) {
            var at = 1
            while (true) {
                val game = Fragile()
                val h = table(game, botDelayMs = 1_000, turnTimeoutMs = timeout)
                h.aPlays()
                val before = h.room.state!!.pile
                h.now = 1_000
                game.arm(at)
                val failed = runCatching { h.room.tick() }.isFailure
                if (game.thrown == 0) break // past the last call of this step
                assertTrue(failed)
                assertEquals(0L, h.room.nextWakeAt, "call $at: the rest of the step is due now")
                val shown = h.room.tick()
                assertEquals(3, h.room.state!!.pile.size, "call $at: bot 2's move is applied once")
                assertEquals(before, h.room.state!!.pile.take(2))
                assertEquals(h.room.state!!.pile, shown.pile("a"), "call $at")
                h.now = 2_000
                h.room.tick()
                assertEquals(4, h.room.state!!.pile.size, "call $at: bot 3 plays its turn")
                assertEquals(0, h.room.state!!.turn)
                at++
            }
            assertTrue(at > 6, "the sweep covered the calls after a move (stopped at $at)")
        }
    }

    @Test
    fun givenBotsWithNoDelay_whenAnyGameCallAfterAPlayersMoveThrows_thenTheNextTickPlaysTheBotsAndShowsTheTable() {
        var at = 1
        while (true) {
            val game = Fragile()
            val h = table(game, botDelayMs = 0, turnTimeoutMs = 10_000)
            game.arm(at)
            val failed = runCatching { h.aPlays() }.isFailure
            if (game.thrown == 0) break
            assertTrue(failed)
            val shown = h.room.tick()
            assertEquals(4, h.room.state!!.pile.size, "call $at: each bot played once")
            assertEquals(h.room.state!!.pile, shown.pile("a"))
            assertEquals(h.room.state!!.pile, shown.pile(HOST_CONN))
            assertEquals(10_000L, h.room.nextWakeAt, "call $at: the host's clock runs")
            at++
        }
        assertTrue(at > 8, "the sweep covered the calls after a move (stopped at $at)")
    }

    @Test
    fun givenAnUnfinishedMove_whenTheHostPausesAndResumes_thenTheTickFinishesItAndNothingIsPlayedMeanwhile() {
        val game = Fragile()
        val h = table(game, botDelayMs = 1_000, turnTimeoutMs = 0)
        game.arm(1)
        assertFailsWith<IllegalStateException> { h.aPlays() }
        h.room.pause()
        assertNull(h.room.nextWakeAt)
        h.now = 60_000
        h.room.resume()
        h.room.tick()
        assertEquals(2, h.room.state!!.pile.size)
        assertEquals(61_000L, h.room.nextWakeAt, "bot 2 gets its full delay")
    }

    /** Host and joiner "a" only, with a 10 s turn clock; the host is next. */
    private fun two(game: Fragile): Harness<FakeState, FakeMove, FakeView> {
        val h = Harness(game, Harness.config(turnTimeoutMs = 10_000))
        h.hello("a"); h.room.onMessage("a", ClientMsg.Ready(true))
        h.room.start(seed = 3)
        return h
    }

    @Test
    fun givenATurnThatRanOutAndKeepsTheTurn_whenTheUpdateThrows_thenTheNextTickDoesNotPlayThatSeatAgain() {
        val game = Fragile().apply { keepsTurn = true }
        val h = two(game)
        h.now = 10_000
        game.arm(2) // the first call is botMove's own isOver, before the move
        assertFailsWith<IllegalStateException> { h.room.tick() }
        assertEquals(1, h.room.state!!.pile.size, "the move was made before the throw")
        h.now = 11_000
        h.room.tick()
        assertEquals(1, h.room.state!!.pile.size)
        assertEquals(21_000L, h.room.nextWakeAt, "the host's next move gets its full time")
    }

    @Test
    fun givenAMoveWhoseUpdateThrew_whenTheNextPlayerMovesBeforeTheTick_thenTheFirstPlayerGetsAFullNewTurn() {
        val game = Fragile()
        val h = two(game)
        h.now = 4_000
        game.arm(1)
        assertFailsWith<IllegalStateException> { h.room.hostMove(FakeMove(h.room.state!!.hands[0].first())) }
        h.now = 5_000
        h.aPlays()
        assertEquals(0, h.room.state!!.turn)
        assertEquals(15_000L, h.room.nextWakeAt)
    }
}
