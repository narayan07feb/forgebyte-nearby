package com.forgebyte.nearby

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** PLAN test 3: one host and three clients over localhost WebSockets. */
class LoopbackTest {
    @get:org.junit.Rule
    val traceRecorder = TraceRecorder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val host = NearbyHost(FakeGame(cardsEach = 6), Harness.config(), scope)

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        host.leave()
        scope.cancel()
    }

    private fun client(gameVersion: Int = Harness.GAME_VERSION) =
        NearbyClient("fake", gameVersion, FakeMove.serializer(), FakeView.serializer(), scope)

    private fun code(port: Int) = JoinCode("127.0.0.1", port, Harness.SECRET, host.fingerprint!!)

    private suspend fun joined(port: Int, n: Int) = (1..n).map { i ->
        val timeline = java.util.Collections.synchronizedList(mutableListOf<String>())
        val t0 = kotlin.time.TimeSource.Monotonic.markNow()
        traceSink = { timeline += "${t0.elapsedNow().inWholeMilliseconds} $it" }
        client().also {
            it.join(code(port), "P$i")
            val s = it.status.first { s -> s == ClientStatus.Connected || s is ClientStatus.Ended }
            traceSink = null
            assertEquals(ClientStatus.Connected, s, "P$i timeline $timeline")
        }
    }

    @Test
    fun givenHostAndThreeClients_whenFullMatchWithADrop_thenEveryoneEndsOnTheHostsState() = runBlocking<Unit> {
        withTimeout(60.seconds) {
            val port = host.open(bindHost = LOOPBACK)
            val clients = joined(port, 3)
            host.lobby.first { it.seats.size == 4 }
            clients.forEach { it.ready(true) }
            host.canStart.first { it }

            // Every seat plays its first card when it is its turn; a reconnect re-checks the turn.
            clients.forEach { c ->
                scope.launch {
                    combine(c.view.filterNotNull(), c.status) { v, s -> v to s }.collect { (v, s) ->
                        if (s == ClientStatus.Connected && v.turn == c.lobby.value!!.yourSeat && v.hand.isNotEmpty()) {
                            c.move(FakeMove(v.hand.first()))
                        }
                    }
                }
            }
            scope.launch {
                host.view.filterNotNull().collect { v ->
                    if (v.turn == 0 && v.hand.isNotEmpty()) host.move(FakeMove(v.hand.first()))
                }
            }
            val seat1Statuses = mutableListOf<ClientStatus>()
            scope.launch { clients[0].status.collect { seat1Statuses += it } }
            scope.launch { // Wi-Fi drop on seat 1 mid-game
                host.view.filterNotNull().first { it.pile.size >= 5 }
                clients[0].dropForTest()
            }
            host.startGame(seed = 11)

            host.lobby.first { it.phase == Phase.OVER }
            assertTrue(ClientStatus.Reconnecting in seat1Statuses, "seat 1 really dropped and came back: $seat1Statuses")
            val final = host.view.value!!
            clients.forEach { c ->
                val v = c.view.first { it?.pile == final.pile }!!
                assertEquals(final.turn, v.turn)
                assertEquals(final.otherCounts[c.lobby.value!!.yourSeat], v.hand.size)
                assertEquals(SeatKind.PLAYER, c.lobby.first { it?.phase == Phase.OVER }!!.seats[c.lobby.value!!.yourSeat].kind)
            }
        }
    }

    @Test
    fun givenClients_whenHostLeaves_thenEveryClientEndsHostLeft() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val clients = joined(host.open(bindHost = LOOPBACK), 2)
            host.leave()
            clients.forEach {
                assertEquals(ClientStatus.Ended(EndReason.HostLeft), it.status.first { s -> s is ClientStatus.Ended })
            }
        }
    }

    @Test
    fun givenOlderApp_whenJoins_thenEndsRefusedWithVersionMismatch() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val port = host.open(bindHost = LOOPBACK)
            val old = client(gameVersion = Harness.GAME_VERSION - 1)
            val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
            val t0 = TimeSource.Monotonic.markNow()
            traceSink = { lines += "${t0.elapsedNow().inWholeMilliseconds} $it" }
            old.join(code(port), "Old")
            val end = old.status.first { it is ClientStatus.Ended } as ClientStatus.Ended
            traceSink = null
            check(end.reason is EndReason.Refused) { "ended ${end.reason}; timeline $lines" }
            assertEquals(RefuseReason.GAME_VERSION_MISMATCH, (end.reason as EndReason.Refused).reason)
            assertEquals(1, host.lobby.value.seats.size)
        }
    }

    @Test
    fun givenKick_whenHostKicksClient_thenClientEndsKicked() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val (c) = joined(host.open(bindHost = LOOPBACK), 1)
            host.kick(1)
            assertEquals(ClientStatus.Ended(EndReason.Kicked), c.status.first { it is ClientStatus.Ended })
            host.lobby.first { it.seats.size == 1 }
        }
    }

    private fun ad(port: Int) = RoomAd("k", "Den", "fake", PROTOCOL_VERSION, Harness.GAME_VERSION, 3, "127.0.0.1", port)

    @Test
    fun givenFoundRoom_whenHostAcceptsRequest_thenClientSeated() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val c = client()
            c.requestJoin(ad(host.open(bindHost = LOOPBACK)), "Asha")
            c.status.first { it == ClientStatus.WaitingForHost }
            val request = host.joinRequests.first { it.isNotEmpty() }.single()
            assertEquals("Asha", request.name)
            host.acceptRequest(request.id, request.checkCode)
            c.status.first { it == ClientStatus.Connected }
            assertEquals(1, c.lobby.value!!.yourSeat)
            host.lobby.first { it.seats.size == 2 }
        }
    }

    @Test
    fun givenFoundRoom_whenHostDeclines_thenClientEndsDeclined() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val c = client()
            val seen = java.util.Collections.synchronizedList(mutableListOf<Any>())
            val t0 = kotlin.time.TimeSource.Monotonic.markNow()
            traceSink = { seen += "${t0.elapsedNow().inWholeMilliseconds} $it" }
            scope.launch { c.status.collect { seen += it } }
            scope.launch { host.joinRequests.collect { seen += "requests $it" } }
            c.requestJoin(ad(host.open(bindHost = LOOPBACK)), "Asha")
            host.joinRequests.first { it.isNotEmpty() }.single().let { host.declineRequest(it.id, it.checkCode) }
            val end = withTimeoutOrNull(10.seconds) { c.status.first { it is ClientStatus.Ended } as ClientStatus.Ended }
                ?: error("never ended; saw $seen")
            traceSink = null
            assertEquals(RefuseReason.DECLINED, (end.reason as EndReason.Refused).reason)
            assertEquals(1, host.lobby.value.seats.size)
        }
    }

    @Test
    fun givenNoHost_whenJoins_thenEndsUnreachable() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val c = NearbyClient("fake", Harness.GAME_VERSION, FakeMove.serializer(), FakeView.serializer(), scope,
                firstConnectFor = 2.seconds)
            val started = TimeSource.Monotonic.markNow()
            c.join(JoinCode("127.0.0.1", 1, Harness.SECRET, "0123456789abcdef"), "Lost")
            assertEquals(ClientStatus.Ended(EndReason.Unreachable), c.status.first { it is ClientStatus.Ended })
            assertTrue(started.elapsedNow() >= 2.seconds, "kept trying for the first-connect time")
        }
    }

    @Test
    fun givenHostNotUpYet_whenClientJoinsFirst_thenFirstConnectRetriesUntilHostOpens() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            // free on loopback now; the host opens it a bit later
            val port = java.net.ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
            val c = client()
            c.requestJoin(ad(port), "Early") // a request: the room key does not exist before the host opens
            kotlinx.coroutines.delay(1_500)
            host.open(port, bindHost = LOOPBACK)
            host.joinRequests.first { it.isNotEmpty() }.single().let { host.acceptRequest(it.id, it.checkCode) }
            assertEquals(ClientStatus.Connected, c.status.first { it == ClientStatus.Connected || it is ClientStatus.Ended })
        }
    }

    @Test
    fun givenTurnTimer_whenNobodyMoves_thenJoinerSeesCountdownAndTheTurnPassesOnItsOwn() = runBlocking<Unit> {
        val timed = NearbyHost(FakeGame(), Harness.config(turnTimeoutMs = 2_000), scope)
        try {
            withTimeout(20.seconds) {
                val port = timed.open(bindHost = LOOPBACK)
                val c = client()
                c.join(JoinCode("127.0.0.1", port, Harness.SECRET, timed.fingerprint!!), "Asha")
                c.status.first { it == ClientStatus.Connected }
                c.ready(true)
                timed.canStart.first { it }
                timed.startGame(seed = 3) // seat 0, the host, moves first and does nothing
                val first = c.turnTimer.first { it != null }!!
                assertEquals(0, first.seat)
                assertTrue(first.remaining in 1.seconds..2.seconds, "about 2 s left: ${first.remaining}")
                assertEquals(0, timed.turnTimer.value!!.seat, "the host sees the same clock")
                val next = c.turnTimer.first { it?.seat == 1 }!!
                assertTrue(next.remaining > 1.seconds, "seat 1 got a fresh clock: ${next.remaining}")
                assertEquals(1, c.view.value!!.turn, "the host's move was played for it")
            }
        } finally {
            // Bounded, so a hanging leave fails here instead of quietly costing minutes (seen once: 267 s, 2026-11-03),
            // and it says which step hung.
            val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
            val t0 = TimeSource.Monotonic.markNow()
            traceSink = { lines += "${t0.elapsedNow().inWholeMilliseconds} $it" }
            try {
                withTimeoutOrNull(10.seconds) { timed.leave() } ?: error("host.leave() hung > 10 s: $lines")
            } finally {
                traceSink = null
            }
        }
    }

    @Test // PR-20 end to end: the joiner's and the host's countdown stop at the pause and come back at the resume
    fun givenTurnTimer_whenHostPausesAndResumes_thenJoinerAndHostClocksStopThenRestart() = runBlocking<Unit> {
        val timed = NearbyHost(FakeGame(), Harness.config(turnTimeoutMs = 60_000), scope) // far past the 20 s test limit
        try {
            val port = timed.open(bindHost = LOOPBACK) // not under the timeout: a cancelled open() may leave its listener
            withTimeout(20.seconds) {
                val c = client()
                c.join(JoinCode("127.0.0.1", port, Harness.SECRET, timed.fingerprint!!), "Asha")
                c.status.first { it == ClientStatus.Connected }
                c.ready(true)
                timed.canStart.first { it }
                timed.startGame(seed = 3)
                c.turnTimer.first { it != null }
                timed.pause()
                c.turnTimer.first { it == null }
                assertEquals(null, timed.turnTimer.value, "the host's own countdown kept running")
                timed.resume()
                val back = c.turnTimer.first { it != null }!!
                assertEquals(0, back.seat)
                assertTrue(back.remaining > 30.seconds, "the time left was not kept: ${back.remaining}")
                assertEquals(0, timed.turnTimer.value!!.seat)
            }
        } finally {
            withTimeoutOrNull(10.seconds) { timed.leave() } ?: error("host.leave() hung > 10 s")
        }
    }

    @Test // the room clock stops at the pause call: a room call that takes the lock first, past the deadline, plays nothing
    fun givenTurnClock_whenAnotherRoomCallRunsPastTheDeadlineBeforeThePauseLands_thenNoMoveAndTheTimeLeftComesBack() = runBlocking<Unit> {
        val timed = NearbyHost(FakeGame(), Harness.config(turnTimeoutMs = 10_000), scope)
        val t = AtomicLong() // the host's real time, moved by hand; the room's timer thread reads it too
        timed.elapsed = { t.get() }
        try {
            timed.open(bindHost = LOOPBACK)
            withTimeout(20.seconds) {
                timed.addBot()
                timed.canStart.first { it }
                timed.startGame(seed = 3) // seat 0, the host, moves first; its clock ends at room time 10 000
                timed.turnTimer.first { it != null }
                t.set(4_000)
                timed.pause {
                    t.set(60_000)
                    timed.declineRequest(999, "none") // a room call that takes the lock before the pause does
                    assertTrue(timed.view.value!!.pile.isEmpty(), "a room call after the app stopped played the turn")
                    assertEquals(null, timed.turnTimer.value, "that call did not apply the pause first")
                }
                assertTrue(timed.view.value!!.pile.isEmpty(), "the host's turn was played after the app stopped")
                assertEquals(null, timed.turnTimer.value)
                t.set(90_000)
                timed.resume()
                val back = timed.turnTimer.first { it != null }!!
                assertEquals(0, back.seat)
                // The exact time left is checked in AwayLogTest; the countdown here runs on the real clock.
            }
        } finally {
            withTimeoutOrNull(10.seconds) { timed.leave() } ?: error("host.leave() hung > 10 s")
        }
    }

    @Test // a pause and a resume that both wait for the room lock: the room still sees the pause, then the resume
    fun givenAQuickPauseAndResume_whenBothWaitForTheRoomLock_thenTheRoomPausesAndResumesAndResendsTheClock() = runBlocking<Unit> {
        val timed = NearbyHost(FakeGame(), Harness.config(turnTimeoutMs = 10_000), scope)
        val t = AtomicLong()
        timed.elapsed = { t.get() }
        try {
            timed.open(bindHost = LOOPBACK)
            withTimeout(20.seconds) {
                timed.addBot()
                timed.canStart.first { it }
                timed.startGame(seed = 3)
                timed.turnTimer.first { it != null }
                val seq = timed.seqView.value!!.seq
                timed.pause {
                    t.set(30_000)
                    timed.resume() // the app came back before the pause took the lock
                }
                assertTrue(timed.seqView.value!!.seq >= seq + 2, "the room did not pause and resume (views not sent again)")
                assertEquals(0, timed.turnTimer.value?.seat)
                assertTrue(timed.view.value!!.pile.isEmpty())
            }
        } finally {
            withTimeoutOrNull(10.seconds) { timed.leave() } ?: error("host.leave() hung > 10 s")
        }
    }

    @Test // leaving does not apply a pause that waits: its due work, a game call that throws, cannot keep the room open
    fun givenAPauseWhoseDueWorkWouldThrow_whenTheHostLeavesBeforeItLands_thenLeaveReturns() = runBlocking<Unit> {
        var t = 0L
        var bug = false
        val game = object : FakeGame() {
            override fun botMove(state: FakeState, seat: Int): FakeMove? = if (bug) error("game bug") else super.botMove(state, seat)
        }
        val timed = NearbyHost(game, Harness.config(turnTimeoutMs = 10_000), scope) // never opened: no socket, no timer
        timed.elapsed = { t }
        timed.addBot()
        timed.startGame(seed = 3) // the host's turn ends at 10 000
        bug = true
        t = 11_000
        timed.pause { timed.leave() } // throws if leave() ran the pause's due work
    }

    @Test // a pause whose caller is cancelled before the room lock: the next room call applies it, at its own time
    fun givenAPauseCallerCancelledBeforeTheRoomLock_whenAnotherRoomCallRuns_thenThePauseIsAppliedFirst() = runBlocking<Unit> {
        var t = 0L
        val timed = NearbyHost(FakeGame(), Harness.config(turnTimeoutMs = 10_000), scope) // never opened: no socket, no timer
        timed.elapsed = { t }
        try {
            timed.addBot()
            timed.startGame(seed = 3) // the host's turn ends at 10 000
            t = 4_000
            launch(start = CoroutineStart.UNDISPATCHED) {
                timed.pause {
                    coroutineContext[Job]!!.cancel()
                    yield() // throws: this caller never takes the room lock
                }
            }.join()
            t = 60_000
            timed.declineRequest(999, "none")
            assertTrue(timed.view.value!!.pile.isEmpty(), "the turn was played after the app stopped")
            assertEquals(null, timed.turnTimer.value, "the pause of the cancelled caller did not reach the room")
        } finally {
            timed.leave()
        }
    }

    /** A pause whose caller is cancelled before the room lock: it is recorded, and only the timer is left to apply it. */
    private suspend fun NearbyHost<*, *, *>.pauseByACancelledCaller() = coroutineScope {
        launch(start = CoroutineStart.UNDISPATCHED) {
            pause {
                coroutineContext[Job]!!.cancel()
                yield() // throws: this caller never takes the room lock
            }
        }
    }

    /** Runs [check] on an opened host in a game, at 4 s of its 10 s turn; then the timer must have applied the pause. */
    private fun withTimerRunning(prepare: (NearbyHost<*, *, *>) -> Unit, check: suspend () -> Unit) = runBlocking<Unit> {
        val timed = NearbyHost(FakeGame(), Harness.config(turnTimeoutMs = 10_000), scope)
        val t = AtomicLong()
        timed.elapsed = { t.get() }
        prepare(timed)
        try {
            timed.open(bindHost = LOOPBACK)
            withTimeout(20.seconds) {
                timed.addBot()
                timed.canStart.first { it }
                timed.startGame(seed = 3)
                timed.turnTimer.first { it != null }
                t.set(4_000)
                check()
                timed.turnTimer.first { it == null }
                assertTrue(timed.view.value!!.pile.isEmpty())
            }
        } finally {
            withTimeoutOrNull(10.seconds) { timed.leave() } ?: error("host.leave() hung > 10 s")
        }
    }

    @Test // the pause comes while the timer sleeps: its wake signal ends that sleep
    fun givenTheTimerSleeps_whenAPauseCallerIsCancelledBeforeTheRoomLock_thenThePauseWakesTheTimer() {
        val armed = AtomicBoolean()
        val drained = AtomicBoolean() // a tick after the setup has ended: it takes any signal the setup left
        val recorded = AtomicBoolean()
        val woken = CompletableDeferred<Boolean>()
        withTimerRunning({ host ->
            host.beforeTimerSleep = {
                if (drained.compareAndSet(true, false)) {
                    host.pauseByACancelledCaller()
                    recorded.set(true)
                }
            }
            host.afterTimerTick = {
                if (recorded.compareAndSet(true, false)) woken.complete(it)
                if (armed.compareAndSet(true, false)) drained.set(true)
            }
        }) {
            armed.set(true)
            assertTrue(woken.await(), "the timer slept its full time with a pause waiting")
        }
    }

    @Test // the pause comes as a tick ends, which takes its wake signal: the timer must not sleep on it
    fun givenATickTakesTheWakeSignalOfAPause_whenTheTimerChoosesItsNextWait_thenItDoesNotSleep() {
        val armed = AtomicBoolean()
        val recorded = AtomicBoolean()
        val wait = CompletableDeferred<Long>()
        val woken = CompletableDeferred<Boolean>()
        withTimerRunning({ host ->
            host.afterTimerTick = {
                if (wait.isCompleted) woken.complete(it)
                if (armed.compareAndSet(true, false)) {
                    host.pauseByACancelledCaller()
                    recorded.set(true)
                }
            }
            host.beforeTimerSleep = { if (recorded.compareAndSet(true, false)) wait.complete(it) }
        }) {
            armed.set(true)
            assertEquals(0L, wait.await())
            assertFalse(woken.await(), "the signal was still there, so this did not test a tick that took it")
        }
    }

    @Test // the host's own wiring of AL-17: a game call slower than the turn time does not eat the turn it starts
    fun givenNewGameSlowerThanTheTurnTime_whenTheHostStarts_thenTheFirstTurnIsNotPlayedBeforeItsTime() = runBlocking<Unit> {
        var t = 0L
        val slow = object : FakeGame() {
            override fun newGame(seats: Int, seed: Long): FakeState {
                t += 15_000
                return super.newGame(seats, seed)
            }
        }
        val timed = NearbyHost(slow, Harness.config(turnTimeoutMs = 10_000), scope) // never opened: no socket, no timer
        timed.elapsed = { t }
        try {
            timed.addBot()
            timed.startGame(seed = 3) // seat 0, the host, moves first
            assertEquals(0, timed.turnTimer.value?.seat, "no countdown for the first turn")
            t += 9_999
            timed.declineRequest(999, "none") // any room call: it plays what is due first
            assertTrue(timed.view.value!!.pile.isEmpty(), "the first turn was played before its time ran out")
            t += 1
            timed.declineRequest(999, "none")
            assertTrue(timed.view.value!!.pile.isNotEmpty(), "the first turn was not played when its time ran out")
        } finally {
            timed.leave()
        }
    }

    @Test // the host's own wiring of AL-13: a game call that throws in the work due before a pause does not lose the pause
    fun givenTheDueWorkOfAPauseThrows_whenARoomCallRunsLater_thenTheHostIsPausedAndNothingIsPlayed() = runBlocking<Unit> {
        var t = 0L
        var bug = false
        val game = object : FakeGame() {
            override fun botMove(state: FakeState, seat: Int): FakeMove? = if (bug) error("game bug") else super.botMove(state, seat)
        }
        val timed = NearbyHost(game, Harness.config(turnTimeoutMs = 10_000), scope) // never opened: no socket, no timer
        timed.elapsed = { t }
        try {
            timed.addBot()
            timed.startGame(seed = 3) // the host's turn ends at 10 000
            bug = true
            t = 11_000
            assertTrue(runCatching { timed.pause() }.isFailure, "the game's error did not reach the caller")
            t = 60_000
            timed.declineRequest(999, "none") // still armed: a room that was not paused would ask the game again and throw
            assertTrue(timed.view.value!!.pile.isEmpty())
        } finally {
            bug = false
            timed.leave()
        }
    }

    @Test // a dropped link may miss a pause: the joiner shows no countdown until the host's view after the reconnect
    fun givenTurnTimer_whenJoinerLinkDropsAndComesBack_thenNoCountdownWhileDownThenTheHostsClockAgain() = runBlocking<Unit> {
        val timed = NearbyHost(FakeGame(), Harness.config(turnTimeoutMs = 60_000), scope)
        try {
            val port = timed.open(bindHost = LOOPBACK)
            withTimeout(20.seconds) {
                val c = client()
                c.join(JoinCode("127.0.0.1", port, Harness.SECRET, timed.fingerprint!!), "Asha")
                c.status.first { it == ClientStatus.Connected }
                c.ready(true)
                timed.canStart.first { it }
                timed.startGame(seed = 3)
                c.turnTimer.first { it != null }
                // Unconfined: each value is recorded on the thread that sets it, so a slow test thread cannot miss the null.
                val seen = java.util.Collections.synchronizedList(mutableListOf<TurnTimer?>())
                val rec = launch(Dispatchers.Unconfined) { c.turnTimer.collect { seen += it } }
                c.dropForTest()
                // The same seq as before the drop comes back after the reconnect; freshLink lets it in.
                withTimeout(15.seconds) { while (seen.size < 3) kotlinx.coroutines.delay(20) }
                rec.cancel()
                assertEquals(listOf(true, false, true), seen.take(3).map { it != null }, "timer before, while down, after")
                assertEquals(0, seen[2]!!.seat)
            }
        } finally {
            withTimeoutOrNull(10.seconds) { timed.leave() } ?: error("host.leave() hung > 10 s")
        }
    }

    @Test
    fun givenJoinCode_whenParsed_thenRoundTripsAndJunkIsNull() {
        val code = JoinCode("192.168.1.7", 40123, "abc", "0123456789abcdef")
        assertEquals(code, JoinCode.parse(code.toString()))
        assertEquals(code, JoinCode.parse("192.168.1.7:40123:abc:0123456789ABCDEF"))
        listOf("", "1.2.3.4", "1.2.3.4:5:x", "1.2.3.4:0:x:0123456789abcdef", "1.2.3.4:99999:x:0123456789abcdef",
            ":5:x:0123456789abcdef", "1.2.3.4:5::0123456789abcdef", "1.2.3.4:5:x:0123", "1.2.3.4:5:x:0123456789abcdeg").forEach {
            assertEquals(null, JoinCode.parse(it), it)
        }
    }
}
