package com.forgebyte.nearby

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** [NearbyClient.leave] while the link is down ends the client here: no more reconnects, own seat cleared, Left. */
class OfflineLeaveTest {
    @get:org.junit.Rule
    val traceRecorder = TraceRecorder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val host = NearbyHost(FakeGame(), Harness.config(), scope)
    private val relays = mutableListOf<Relay>()

    @AfterTest
    fun tearDown() = runBlocking {
        relays.forEach { it.close() }
        scope.cancel()
        host.leave()
    }

    /** Forwards to the host; while [closed] it takes each new connection and closes it at once (host unreachable). */
    private class Relay(target: Int) {
        private val server = ServerSocket(0, 50, InetAddress.getByName(LOOPBACK))
        val port: Int = server.localPort
        @Volatile var closed = false
        @Volatile private var frozen = false
        val accepted = AtomicInteger()
        private val sockets = java.util.Collections.synchronizedList(mutableListOf<Socket>())

        init {
            thread(isDaemon = true) {
                while (true) {
                    val joiner = runCatching { server.accept() }.getOrNull() ?: break
                    accepted.incrementAndGet()
                    if (closed) { runCatching { joiner.close() }; continue }
                    val toHost = Socket(LOOPBACK, target)
                    sockets += listOf(joiner, toHost)
                    pump(joiner, toHost)
                    pump(toHost, joiner)
                }
            }
        }

        private fun pump(from: Socket, to: Socket) = thread(isDaemon = true) {
            runCatching {
                val buf = ByteArray(4096)
                while (true) {
                    val n = from.getInputStream().read(buf)
                    if (n < 0) break
                    if (!frozen) to.getOutputStream().write(buf, 0, n)
                }
            }
            runCatching { to.close() }
            runCatching { from.close() }
        }

        /** From now on bytes go nowhere and no socket closes: a half-open link neither side has noticed. */
        fun freeze() { frozen = true }

        fun close() {
            runCatching { server.close() }
            synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
        }
    }

    private fun client(store: SeatStore) =
        NearbyClient("fake", Harness.GAME_VERSION, FakeMove.serializer(), FakeView.serializer(), scope, seatStore = store)

    private class Offline(val c: NearbyClient<FakeMove, FakeView>, val relay: Relay, val job: kotlinx.coroutines.Job)

    /** A seated client whose link is down and that is trying to reconnect. */
    private suspend fun offline(store: SeatStore): Offline {
        val relay = Relay(host.open(bindHost = LOOPBACK)).also { relays += it }
        val c = client(store)
        val job = c.join(JoinCode(LOOPBACK, relay.port, Harness.SECRET, host.fingerprint!!), "Asha")
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Connected } } ?: error("not seated: ${c.status.value}")
        relay.closed = true
        c.dropForTest()
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Reconnecting } } ?: error("no reconnect: ${c.status.value}")
        return Offline(c, relay, job)
    }

    /** [NearbyClient.leave] cannot be cut by a timeout (it finishes once started), so it runs apart and is awaited. */
    private suspend fun NearbyClient<FakeMove, FakeView>.leaveWithin(): Boolean {
        val call = scope.async { leave() }
        return withTimeoutOrNull(15.seconds) { call.await() } != null
    }

    @Test
    fun givenTheLinkIsDown_whenTheClientLeaves_thenItEndsLeftClearsItsSeatAndStopsReconnecting() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val (c, relay, job) = offline(store).let { Triple(it.c, it.relay, it.job) }
        assertTrue(c.leaveWithin(), "leave() returned")
        assertEquals(ClientStatus.Ended(EndReason.Left), c.status.value, "leave() returns after the end")
        assertTrue(job.isCompleted, "the reconnect loop has stopped when leave() returns")
        assertEquals(null, store.load(), "the client's own saved seat is cleared")
        assertTrue(withTimeoutOrNull(5.seconds) { c.httpClosed.join() } != null, "the HTTP client is closed")
        delay(500) // a connection the kernel had already taken is counted by now
        val tries = relay.accepted.get()
        delay(2_500) // the loop retries about once a second while it runs
        assertEquals(tries, relay.accepted.get(), "no reconnect attempt after leave()")
        assertEquals(ClientStatus.Ended(EndReason.Left), c.status.value, "nothing changes the end afterwards")
        val lobby = host.lobby.value
        assertEquals(listOf("Host", "Asha"), lobby.seats.map { it.name }, "the host was not told: it keeps the seat")
        assertTrue(!lobby.seats[1].connected, "the kept seat shows as not connected")
    }

    @Test
    fun givenTheHostIsReachableAgain_whenTheClientLeavesWhileReconnecting_thenItDoesNotComeBack() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val o = offline(store)
        val c = o.c
        o.relay.closed = false // the next reconnect attempt would get through
        assertTrue(c.leaveWithin(), "leave() returned")
        delay(3_000) // a few retry rounds
        assertEquals(ClientStatus.Ended(EndReason.Left), c.status.value, "the client does not reconnect after leave()")
        val lobby = withTimeoutOrNull(10.seconds) { host.lobby.first { it.seats.size == 2 && !it.seats[1].connected } }
        assertEquals(listOf("Host", "Asha"), lobby?.seats?.map { it.name }, "the host keeps the seat, not connected: ${host.lobby.value}")
        assertEquals(null, store.load(), "the client's own saved seat is cleared")
    }

    @Test
    fun givenANewerSeatInTheStore_whenTheClientLeavesOffline_thenTheNewerSeatStays() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val c = offline(store).c
        val newer = SavedSeat(LOOPBACK, 1, "fp", "fake", "Newer", "newer-token")
        store.save(newer)
        assertTrue(c.leaveWithin(), "leave() returned")
        assertEquals(ClientStatus.Ended(EndReason.Left), c.status.value)
        assertEquals(newer, store.load(), "only the seat this client saved may be cleared")
    }

    @Test
    fun givenAConnectedClient_whenItLeaves_thenTheHostFreesTheSeatAtOnce() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val c = client(store)
        c.join(JoinCode(LOOPBACK, host.open(bindHost = LOOPBACK), Harness.SECRET, host.fingerprint!!), "Asha")
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Connected } } ?: error("not seated")
        assertTrue(c.leaveWithin(), "leave() returned")
        assertEquals(ClientStatus.Ended(EndReason.Left), c.status.value)
        assertEquals(null, store.load())
        val lobby = withTimeoutOrNull(5.seconds) { host.lobby.first { it.seats.size == 1 } }
        assertEquals(listOf("Host"), lobby?.seats?.map { it.name }, "the host was told: the seat is gone, not kept: ${host.lobby.value}")
    }

    @Test
    fun givenARequestWaitingForTheHost_whenTheClientLeaves_thenTheRequestGoesAndTheClientEndsLeft() = runBlocking<Unit> {
        val c = client(InMemorySeatStore())
        c.requestJoin(RoomAd("k", "Den", "fake", PROTOCOL_VERSION, Harness.GAME_VERSION, 3, LOOPBACK, host.open(bindHost = LOOPBACK)), "Asha")
        withTimeoutOrNull(10.seconds) { host.joinRequests.first { it.isNotEmpty() } } ?: error("no request")
        assertTrue(c.leaveWithin(), "leave() returned")
        assertEquals(ClientStatus.Ended(EndReason.Left), c.status.value)
        assertTrue(withTimeoutOrNull(10.seconds) { host.joinRequests.first { it.isEmpty() } } != null, "the request is gone")
        assertEquals(listOf("Host"), host.lobby.value.seats.map { it.name })
    }

    @Test
    fun givenTheLinkIsDown_whenLeaveIsCalledTwice_thenBothReturnAndTheClientEndsLeft() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val c = offline(store).c
        val a = scope.async { c.leave() }
        val b = scope.async { c.leave() }
        assertTrue(withTimeoutOrNull(15.seconds) { a.await(); b.await() } != null, "both calls returned")
        assertEquals(ClientStatus.Ended(EndReason.Left), c.status.value)
        assertEquals(null, store.load())
    }

    @Test
    fun givenNoJoinYet_whenTheClientLeaves_thenALaterJoinStillConnectsAndReconnects() = runBlocking<Unit> {
        val c = client(InMemorySeatStore())
        assertTrue(c.leaveWithin(), "leave() returned")
        c.join(JoinCode(LOOPBACK, host.open(bindHost = LOOPBACK), Harness.SECRET, host.fingerprint!!), "Asha")
        assertEquals(ClientStatus.Connected, withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Connected } })
        c.dropForTest()
        // A leave() that had marked this client as leaving would end it Left here instead of reconnecting.
        assertEquals(ClientStatus.Reconnecting, withTimeoutOrNull(10.seconds) { c.status.first { it is ClientStatus.Reconnecting || it is ClientStatus.Ended } })
    }

    @Test
    fun givenAKickedClient_whenTheAppCallsLeave_thenItStaysKicked() = runBlocking<Unit> {
        val c = client(InMemorySeatStore())
        c.join(JoinCode(LOOPBACK, host.open(bindHost = LOOPBACK), Harness.SECRET, host.fingerprint!!), "Asha")
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Connected } } ?: error("not seated")
        host.kick(1)
        withTimeoutOrNull(10.seconds) { c.status.first { it is ClientStatus.Ended } } ?: error("not ended")
        assertTrue(c.leaveWithin(), "leave() returned")
        assertEquals(ClientStatus.Ended(EndReason.Kicked), c.status.value, "a client that already ended keeps its end")
    }

    /** An app's store that runs [onLoad] inside each [load]. */
    private class HookStore : SeatStore {
        private val inner = InMemorySeatStore()
        @Volatile var onLoad: () -> Unit = {}
        override fun load(): SavedSeat? { onLoad(); return inner.load() }
        override fun save(seat: SavedSeat) = inner.save(seat)
        override fun clear() = inner.clear()
    }

    @Test
    fun givenAKickedClientInItsLastStoreRead_whenTheAppLeavesMeanwhile_thenTheClientEndsKicked() = runBlocking<Unit> {
        val store = HookStore()
        val c = client(store)
        val job = c.join(JoinCode(LOOPBACK, host.open(bindHost = LOOPBACK), Harness.SECRET, host.fingerprint!!), "Asha")
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Connected } } ?: error("not seated")
        var call: kotlinx.coroutines.Deferred<Unit>? = null
        var cancelSeen = false
        store.onLoad = { // the kick's ownership read: the loop has chosen Kicked, leave() cancels it here
            store.onLoad = {}
            call = scope.async { c.leave() }
            Thread.sleep(500) // the cancel lands while the read runs
            cancelSeen = job.isCancelled
        }
        host.kick(1)
        withTimeoutOrNull(10.seconds) { while (call == null) delay(20) } ?: error("the end never read the store")
        assertTrue(withTimeoutOrNull(15.seconds) { call!!.await() } != null, "leave() returned")
        assertTrue(cancelSeen, "leave() cancelled the loop inside its last store read")
        assertEquals(ClientStatus.Ended(EndReason.Kicked), c.status.value, "the end the loop had chosen stays")
        assertEquals(null, store.load(), "a kick still clears the client's own seat")
    }

    @Test
    fun givenTheLoopJustChoseUnreachable_whenTheAppLeavesMeanwhile_thenItEndsUnreachableAndKeepsTheSeat() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val o = offline(store)
        val kept = store.load() ?: error("no seat")
        o.c.retryFor = 1.seconds // the host stays unreachable: give up soon
        var call: kotlinx.coroutines.Deferred<Unit>? = null
        var cancelSeen = false
        traceSink = {
            if (it == "joiner: ended ${EndReason.Unreachable}" && call == null) {
                call = scope.async { o.c.leave() }
                Thread.sleep(500) // the cancel lands before the loop reports its end
                cancelSeen = o.job.isCancelled
            }
        }
        try {
            withTimeoutOrNull(15.seconds) { while (call == null) delay(20) } ?: error("the loop never chose Unreachable")
            assertTrue(withTimeoutOrNull(15.seconds) { call!!.await() } != null, "leave() returned")
        } finally {
            traceSink = null
        }
        assertTrue(cancelSeen, "leave() cancelled the loop right after it chose Unreachable")
        assertEquals(ClientStatus.Ended(EndReason.Unreachable), o.c.status.value, "the end the loop had chosen stays")
        assertEquals(kept, store.load(), "Unreachable keeps the seat for a later resume")
    }

    @Test
    fun givenAnUnreachableEnd_whenTheAppCallsLeave_thenItStaysUnreachableAndKeepsTheSeat() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val o = offline(store)
        o.c.retryFor = 1.seconds // the host stays unreachable: give up soon
        withTimeoutOrNull(15.seconds) { o.c.status.first { it == ClientStatus.Ended(EndReason.Unreachable) } } ?: error("not ended: ${o.c.status.value}")
        val kept = store.load() ?: error("Unreachable keeps the seat for a later resume")
        assertTrue(o.c.leaveWithin(), "leave() returned")
        assertEquals(ClientStatus.Ended(EndReason.Unreachable), o.c.status.value)
        assertEquals(kept, store.load(), "leave() after the end changes nothing")
    }

    @Test
    fun givenTheAppCancelledTheJoinJob_whenItCallsLeave_thenTheSeatIsClearedAndTheClientEndsLeft() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val o = offline(store)
        o.job.cancel()
        o.job.join()
        assertTrue(store.load() != null, "a cancel alone keeps the seat")
        assertTrue(o.c.leaveWithin(), "leave() returned")
        assertEquals(ClientStatus.Ended(EndReason.Left), o.c.status.value)
        assertEquals(null, store.load(), "leave() gives the seat up")
    }

    @Test
    fun givenAResumeJustStarted_whenTheClientLeavesAtOnce_thenTheResumedSeatIsCleared() = runBlocking<Unit> {
        val seat = SavedSeat(LOOPBACK, 9, "fp", "fake", "Asha", "resumed-token") // port 9: nothing answers there
        val store = InMemorySeatStore().apply { save(seat) }
        val c = client(store)
        c.resume(seat)
        assertTrue(c.leaveWithin(), "leave() returned")
        assertEquals(ClientStatus.Ended(EndReason.Left), c.status.value)
        assertEquals(null, store.load(), "the seat this client resumed is cleared")
    }

    @Test
    fun givenTheOldWorkaround_whenTheAppCallsLeaveThenCancelsTheJob_thenTheClientEndsLeft() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val o = offline(store)
        assertTrue(o.c.leaveWithin(), "leave() returned")
        o.job.cancel() // the v0.4.1 KDoc told apps to do this; it is harmless now
        assertEquals(ClientStatus.Ended(EndReason.Left), o.c.status.value)
        assertEquals(null, store.load())
    }

    @Test
    fun givenAHalfOpenLink_whenTheClientLeaves_thenItEndsLeftWithinTheLeaveWait() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val relay = Relay(host.open(bindHost = LOOPBACK)).also { relays += it }
        val c = client(store)
        c.join(JoinCode(LOOPBACK, relay.port, Harness.SECRET, host.fingerprint!!), "Asha")
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Connected } } ?: error("not seated")
        relay.freeze() // the Wi-Fi is gone but neither side has noticed: bytes go nowhere
        val took = kotlin.time.measureTime { assertTrue(c.leaveWithin(), "leave() returned") }
        assertEquals(ClientStatus.Ended(EndReason.Left), c.status.value)
        assertEquals(null, store.load())
        assertTrue(took < 12.seconds, "leave() is bounded: $took")
    }

    @Test
    fun givenTheLinkIsDown_whenTheLeaveCallerIsCancelled_thenTheClientStillEndsLeft() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val c = offline(store).c
        val call = scope.launch(start = CoroutineStart.UNDISPATCHED) { c.leave() } // runs up to its first wait
        call.cancel() // the app's screen goes away right after the tap
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Ended(EndReason.Left) } }
            ?: error("the leave did not finish: ${c.status.value}")
        assertEquals(null, store.load(), "the seat is cleared even so")
    }
}
