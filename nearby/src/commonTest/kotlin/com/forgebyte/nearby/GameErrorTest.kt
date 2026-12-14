package com.forgebyte.nearby

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A room call is all or nothing when the game throws in it. Each sweep makes the game throw in its first call, then in
 * its second, and so on, tries the room call again, and compares the room with a twin whose game never threw.
 */
class GameErrorTest {
    /** Throws once, in the [arm]-th call to the game from now. */
    private class Fragile(cards: Int = 4, private val keepsTurn: Boolean = false) : FakeGame(cards) {
        private var left = 0
        var thrown = false

        fun arm(call: Int) { left = call; thrown = false }

        private fun call() {
            if (left > 0 && --left == 0) { thrown = true; error("game bug") }
        }

        override fun newGame(seats: Int, seed: Long) = super.newGame(seats, seed).also { call() }
        override fun apply(state: FakeState, seat: Int, move: FakeMove) =
            super.apply(state, seat, move).map { if (keepsTurn) it.copy(turn = state.turn) else it }.also { call() }

        override fun viewFor(state: FakeState, seat: Int) = super.viewFor(state, seat).also { call() }
        override fun isOver(state: FakeState) = super.isOver(state).also { call() }
        override fun currentSeat(state: FakeState, seatCount: Int) = state.turn.also { call() }
        override fun nextBotMove(state: FakeState, botSeats: Set<Int>, seatCount: Int) =
            (if (state.turn in botSeats && !super.isOver(state)) BotMove(state.turn, FakeMove(state.hands[state.turn].first())) else null)
                .also { call() }
    }

    private class Table(val game: Fragile, botDelayMs: Long, turnTimeoutMs: Long) {
        val h = Harness(game, Harness.config(botDelayMs = botDelayMs, turnTimeoutMs = turnTimeoutMs))
        var token = ""

        /** Welcomes carry a fresh token each time, also one that was undone: only that differs between the twins. */
        fun List<RoomOutput>.noTokens() = map { o ->
            ((o as? RoomOutput.Send)?.msg as? HostMsg.Welcome)?.let { token = it.reconnectToken; o.copy(msg = it.copy(reconnectToken = "")) } ?: o
        }

        fun tick() = h.room.tick().noTokens()
        fun hostPlays() = h.room.hostMove(FakeMove(h.room.state!!.hands[0].first())).noTokens()
        fun aPlays() = h.room.onMessage(
            "a", ClientMsg.Move(NearbyProtocol.json.encodeToJsonElement(FakeMove.serializer(), FakeMove(h.room.state!!.hands[1].first())), null),
        ).noTokens()

        /** All that a screen or the timer can see of the room now. */
        fun seen() = listOf(h.room.phase, h.room.state, h.room.nextWakeAt, h.room.hostLobby, h.room.canStart, h.room.joinRequests, h.room.isPaused)
    }

    /** Host and joiner "a", with [bots] bots behind them, not started. */
    private fun lobby(bots: Int, botDelayMs: Long, turnTimeoutMs: Long, game: Fragile) = Table(game, botDelayMs, turnTimeoutMs).apply {
        h.hello("a").noTokens()
        h.room.onMessage("a", ClientMsg.Ready(true))
        repeat(bots) { h.room.addBot() }
        h.request("late") // refused by the start: an undone start must keep it
    }

    /**
     * Runs [before] and then [call] on two rooms, one of which throws in its n-th game call from then on, for every n.
     * That room must look untouched; after a pause and resume of both, [call] again must do all that the twin's did.
     */
    private fun sweep(name: String, atLeast: Int, table: () -> Table, before: Table.() -> Unit = {}, pause: Boolean = true, call: Table.() -> List<RoomOutput>) {
        var n = 1
        while (true) {
            val twin = table().apply(before)
            val room = table().apply(before)
            val was = room.seen()
            room.game.arm(n)
            val error = runCatching { room.call() }.exceptionOrNull()
            if (!room.game.thrown) break // past the last game call
            val at = "$name, game call $n"
            assertEquals("game bug", assertNotNull(error, at).message, at)
            assertEquals(was, room.seen(), at)
            if (pause) for (t in listOf(twin, room)) t.apply {
                h.room.pause(); h.now += 60_000
                val paused = h.room.state
                h.room.tick() // nothing is played while the host is away
                assertEquals(paused, h.room.state, at)
                h.room.resume()
            }
            assertEquals(twin.run { call() }, room.run { call() }, at)
            repeat(6) {
                assertEquals(twin.seen(), room.seen(), at)
                for (t in listOf(twin, room)) t.h.now += 1_000
                assertEquals(twin.tick(), room.tick(), at)
            }
            n++
        }
        assertTrue(n > atLeast, "$name: the sweep stopped at game call $n")
    }

    @Test
    fun givenAGameThatThrowsInAnyCall_whenTheHostStarts_thenTheLobbyIsUntouchedAndTheNextStartDeals() {
        for (delay in listOf(0L, 1_000L)) sweep("start", 5, { lobby(1, delay, 10_000, Fragile()) }) { h.room.start(seed = 3).noTokens() }
    }

    @Test
    fun givenAGameThatThrowsInAnyCall_whenAPlayerMoves_thenTheMoveIsUndoneAndCanBePlayedAgain() {
        for (delay in listOf(0L, 1_000L)) for (timeout in listOf(0L, 10_000L)) for (keeps in listOf(false, true)) {
            sweep("move", 4, { lobby(2, delay, timeout, Fragile(keepsTurn = keeps)) }, { h.room.start(seed = 3); h.now = 4_000 }) { hostPlays() }
        }
        sweep("last move", 3, { lobby(0, 0, 10_000, Fragile(cards = 1)) }, { h.room.start(seed = 3) }) { hostPlays() }
    }

    @Test
    fun givenAGameThatThrowsInAnyCall_whenABotsMoveOrATurnIsDue_thenTheNextTickPlaysItOnce() {
        for (pause in listOf(false, true)) { // a pause plays the due work itself, before it stops the room
            sweep("bot", 6, { lobby(2, 1_000, 10_000, Fragile()) }, { botIsDue() }, pause) { tick() }
            for (delay in listOf(0L, 1_000L)) for (keeps in listOf(false, true)) {
                sweep("turn", 6, { lobby(2, delay, 10_000, Fragile(keepsTurn = keeps)) }, { h.room.start(seed = 3); h.now = 10_000 }, pause) { tick() }
            }
        }
    }

    private fun Table.botIsDue() { h.room.start(seed = 3); hostPlays(); aPlays(); h.now = 1_000 }

    @Test // some players' views are made before the one that throws: they must not go out with the other call
    fun givenAGameThatThrowsInAnyCall_whenAnotherRoomCallMeetsTheDueMove_thenNothingOfThatMoveGoesOut() {
        var n = 1
        while (true) {
            val t = lobby(2, 1_000, 10_000, Fragile()).apply { botIsDue() }
            val was = t.seen()
            t.game.arm(n)
            var told: Throwable? = null
            t.h.room.afterDueWork = { told = it }
            val out = t.h.room.declineRequest(99, "none")
            if (!t.game.thrown) break
            assertEquals(emptyList(), out, "game call $n")
            assertEquals(was, t.seen(), "game call $n")
            assertEquals("game bug", told?.message, "the host hears of it, also when the next try goes well")
            n++
        }
        assertTrue(n > 6)
    }

    @Test
    fun givenAGameThatThrowsInAnyCall_whenAPlayerIsReplacedLeavesOrComesBack_thenTheSeatChangesWholeOrNotAtAll() {
        for (delay in listOf(0L, 1_000L)) {
            val table = { lobby(2, delay, 100_000, Fragile()) }
            // No pause here: it gives an away seat a fresh window.
            sweep("window", 3, table, { h.room.start(seed = 3); h.room.onDisconnect("a"); h.now = Harness.WINDOW }, pause = false) { tick() }
            sweep("leave", 3, table, { h.room.start(seed = 3) }) { h.room.onMessage("a", ClientMsg.Leave).noTokens() }
            sweep("kick", 3, table, { h.room.start(seed = 3) }) { h.room.kick(1).noTokens() }
            sweep("back", 3, table, { h.room.start(seed = 3); h.room.onDisconnect("a"); h.now = Harness.WINDOW; tick() }) {
                h.hello("a2", token = token).noTokens()
            }
        }
    }

    /** Host and "a", with the host's turn run out and a game that throws on it until [fixed] is called. */
    private class Stuck {
        var bug = true
        var moveBug = false // a's own move throws
        private val game = object : FakeGame() {
            override fun apply(state: FakeState, seat: Int, move: FakeMove) = if (moveBug && seat == 1) error("game bug") else super.apply(state, seat, move)
            override fun botMove(state: FakeState, seat: Int) = if (bug) error("game bug") else super.botMove(state, seat)
            override fun currentSeat(state: FakeState, seatCount: Int) = state.turn // the default asks botMove
        }
        val h = Harness(game, Harness.config(turnTimeoutMs = 10_000))

        init {
            h.hello("a"); h.room.onMessage("a", ClientMsg.Ready(true)); h.room.start(seed = 3)
            h.now = 10_000
        }
    }

    @Test // before: the error came out of whichever call came next, and that call was lost (a dropped seat stayed "connected")
    fun givenDueWorkThatThrows_whenOtherRoomCallsCome_thenTheyStillRunAndOnlyTheTickThrows() {
        with(Stuck()) {
            assertFailsWith<IllegalStateException> { h.room.tick() }
            h.room.onDisconnect("a")
            assertFalse(h.room.hostLobby.seats[1].connected)
            assertTrue(h.room.nextWakeAt!! <= h.now, "the turn is still due")
            h.room.hostMove(FakeMove(h.room.state!!.hands[0].first())) // the player can still play the stuck turn
            assertEquals(1, h.room.state!!.pile.size)
        }
        with(Stuck()) {
            h.room.pause()
            assertTrue(h.room.isPaused)
            assertNull(h.room.nextWakeAt)
            h.now = 70_000
            h.room.resume()
            bug = false
            h.room.tick()
            assertEquals(1, h.room.state!!.pile.size)
        }
    }

    @Test
    fun givenAGameThatCannotMakeViews_whenTheHostPausesAndResumes_thenBothStandAndTheTurnKeepsItsTime() {
        for (throwAt in 1..2) {
            val game = Fragile()
            val t = lobby(0, 0, 10_000, game).apply { h.room.start(seed = 3) }
            val told = mutableListOf<String?>()
            t.h.room.onViewError = { told += it.message }
            t.h.now = 4_000
            game.arm(throwAt)
            val away = t.h.room.pause()
            assertTrue(game.thrown && t.h.room.isPaused)
            assertFalse(away.to("a").filterIsInstance<HostMsg.LobbyUpdate>().last().lobby.seats[0].connected)
            t.h.now = 60_000
            game.arm(throwAt)
            val back = t.h.room.resume()
            assertTrue(game.thrown)
            assertEquals(0, (away + back).count { it is RoomOutput.Send && it.msg is HostMsg.View }, "no half set of views")
            assertFalse(t.h.room.isPaused)
            assertEquals(66_000L, t.h.room.nextWakeAt)
            assertEquals(listOf<String?>("game bug", "game bug"), told)
        }
    }

    @Test // else the host would end its wait for work that is due again
    fun givenDueWorkThatGoesWell_whenTheCallItselfIsUndone_thenTheHostIsNotToldThatItWentWell() {
        with(Stuck()) {
            val told = mutableListOf<Throwable?>()
            h.room.afterDueWork = { told += it }
            h.room.declineRequest(99, "none")
            assertEquals("game bug", told.single()?.message)
            bug = false
            moveBug = true
            val move = NearbyProtocol.json.encodeToJsonElement(FakeMove.serializer(), FakeMove(h.room.state!!.hands[1].first()))
            // The host's due turn goes well, then a's own move throws.
            assertFailsWith<IllegalStateException> { h.room.onMessage("a", ClientMsg.Move(move, null)) }
            assertEquals(1, told.size)
            assertEquals(0, h.room.state!!.pile.size)
            h.room.declineRequest(99, "none")
            assertEquals(null, told[1])
            assertEquals(1, h.room.state!!.pile.size, "the host's due turn is played now")
        }
    }

    @Test
    fun givenAnErrorAfterTheClocksMoved_whenTheHostResumes_thenTheRoomIsStillPausedAndTheNextResumeGivesTheRightTime() {
        var bug = false
        val h = Harness(object : FakeGame() { override val gameId get() = if (bug) error("game bug") else "fake" }, Harness.config(turnTimeoutMs = 10_000))
        h.hello("a"); h.room.onMessage("a", ClientMsg.Ready(true)); h.room.start(seed = 3)
        h.now = 4_000; h.room.pause()
        h.now = 60_000; bug = true
        assertFailsWith<IllegalStateException> { h.room.resume() }
        assertTrue(h.room.isPaused)
        h.now = 70_000; bug = false
        h.room.resume()
        assertEquals(76_000L, h.room.nextWakeAt)
    }
}
