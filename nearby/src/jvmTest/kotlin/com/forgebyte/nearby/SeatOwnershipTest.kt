package com.forgebyte.nearby

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A running client changes the shared [SeatStore] only while it holds the seat this client saved or resumed. */
class SeatOwnershipTest {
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
        private val server = ServerSocket(0, 50, InetAddress.getByName(LOOPBACK)) // IPv4, as the host binds
        val port: Int = server.localPort
        @Volatile var closed = false
        private val sockets = java.util.Collections.synchronizedList(mutableListOf<Socket>())

        init {
            thread(isDaemon = true) {
                while (true) {
                    val joiner = runCatching { server.accept() }.getOrNull() ?: break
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
                    to.getOutputStream().write(buf, 0, n)
                }
            }
            runCatching { to.close() }
            runCatching { from.close() }
        }

        fun close() {
            runCatching { server.close() }
            synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
        }
    }

    private fun client(store: SeatStore) =
        NearbyClient("fake", Harness.GAME_VERSION, FakeMove.serializer(), FakeView.serializer(), scope, seatStore = store)

    private suspend fun NearbyClient<FakeMove, FakeView>.joinedVia(port: Int) {
        join(JoinCode(LOOPBACK, port, Harness.SECRET, host.fingerprint!!), "Asha")
        assertEquals(ClientStatus.Connected, withTimeoutOrNull(10.seconds) { status.first { it == ClientStatus.Connected } })
    }

    private suspend fun NearbyClient<FakeMove, FakeView>.ended(): ClientStatus.Ended? =
        withTimeoutOrNull(10.seconds) { status.first { it is ClientStatus.Ended } } as? ClientStatus.Ended

    private val otherSeat = SavedSeat(LOOPBACK, 1, "fp", "fake", "Newer", "newer-token")

    /** An app's store that runs [onLoad] inside each [load]: a cancel that lands while the disk read runs. */
    private class HookStore : SeatStore {
        private val inner = InMemorySeatStore()
        @Volatile var onLoad: () -> Unit = {}
        override fun load(): SavedSeat? { onLoad(); return inner.load() }
        override fun save(seat: SavedSeat) = inner.save(seat)
        override fun clear() = inner.clear()
    }

    /**
     * A store whose next [load] reads, then waits after [entered] until [release]: the owner check of a slow disk.
     * [calls] logs each call in order; [peek] reads the seat without a logged or failing load.
     */
    private class SlowReadStore : SeatStore {
        private val inner = InMemorySeatStore()
        @Volatile var pauseAfterRead = false
        @Volatile var failLoad = false
        @Volatile var releaseTimedOut = false
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        fun peek(): SavedSeat? = inner.load()
        fun callsSince(mark: Int): List<String> = synchronized(calls) { calls.drop(mark) }
        override fun load(): SavedSeat? {
            if (failLoad) { calls += "load failed"; error("disk read failed") }
            calls += "load"
            val seat = inner.load()
            if (pauseAfterRead) {
                pauseAfterRead = false
                entered.countDown()
                if (!release.await(10, TimeUnit.SECONDS)) releaseTimedOut = true
            }
            return seat
        }
        override fun save(seat: SavedSeat) { calls += "save ${seat.name}"; inner.save(seat) }
        override fun clear() { calls += "clear"; inner.clear() }
    }

    /** The old client is paused inside its end check (it holds the store lock while it waits). */
    private suspend fun kickedAndPaused(store: SlowReadStore, port: Int): NearbyClient<FakeMove, FakeView> {
        val old = client(store)
        old.joinedVia(port)
        store.pauseAfterRead = true
        host.kick(1)
        assertTrue(store.entered.await(10, TimeUnit.SECONDS), "the old client's owner check started")
        return old
    }

    /** A new client that reached the line just before its Welcome's save waits for the store lock. */
    private suspend fun freshAtTheSave(store: SlowReadStore, port: Int): kotlinx.coroutines.Job {
        val fresh = client(store)
        val atSave = CompletableDeferred<Unit>()
        fresh.beforeWelcomeSave = { atSave.complete(Unit) }
        val job = fresh.join(JoinCode(LOOPBACK, port, Harness.SECRET, host.fingerprint!!), "Bea")
        assertTrue(withTimeoutOrNull(10.seconds) { atSave.await() } != null, "the new client read its Welcome")
        delay(300) // a save that does not wait for the old client's lock lands here
        assertTrue("save Bea" !in store.calls, "the new save waits while the old client checks: ${store.calls}")
        return job
    }

    @Test
    fun givenAnOldClientChecksItsSeat_whenANewClientsWelcomeArrives_thenTheNewSeatIsSavedAfterTheClear() = runBlocking<Unit> {
        val store = SlowReadStore()
        val port = host.open(bindHost = LOOPBACK)
        val old = kickedAndPaused(store, port)
        val mark = store.calls.size
        try {
            freshAtTheSave(store, port)
            store.release.countDown()
            assertEquals(ClientStatus.Ended(EndReason.Kicked), old.ended())
            withTimeoutOrNull(10.seconds) { while ("save Bea" !in store.calls) delay(20) }
        } finally {
            store.release.countDown()
        }
        assertTrue(!store.releaseTimedOut, "the old client's read was released by the test")
        assertEquals(listOf("clear", "save Bea"), store.callsSince(mark), "the old clear runs first, then the new save")
        assertEquals("Bea", store.peek()?.name, "the new client's seat is in the store")
    }

    @Test
    fun givenAWelcomeSaveHeldBackByAnotherClient_whenTheAppCancelsTheNewClient_thenItsSeatIsStillSaved() = runBlocking<Unit> {
        val store = SlowReadStore()
        val port = host.open(bindHost = LOOPBACK)
        val old = kickedAndPaused(store, port)
        val mark = store.calls.size
        try {
            val job = freshAtTheSave(store, port)
            job.cancel()
            store.release.countDown()
            assertTrue(withTimeoutOrNull(10.seconds) { job.join() } != null, "the cancelled client ended")
            assertEquals(ClientStatus.Ended(EndReason.Kicked), old.ended())
        } finally {
            store.release.countDown()
        }
        assertTrue(!store.releaseTimedOut, "the old client's read was released by the test")
        assertEquals(listOf("clear", "save Bea"), store.callsSince(mark), "the cancelled Welcome's save still ran, after the clear")
        assertEquals("Bea", store.peek()?.name, "the Welcome's save finished")
    }

    @Test
    fun givenTheStoreFailsToLoad_whenTheLinkDrops_thenTheClientGoesToReconnectingAndStampsNothing() = runBlocking<Unit> {
        val store = SlowReadStore()
        val relay = Relay(host.open(bindHost = LOOPBACK)).also { relays += it }
        val c = client(store)
        c.joinedVia(relay.port)
        val saved = store.peek()
        store.failLoad = true
        relay.closed = true
        c.dropForTest()
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Reconnecting } } ?: error("no reconnect: ${c.status.value}")
        assertTrue("load failed" in store.calls, "the drop's owner check read the store: ${store.calls}")
        assertEquals(saved, store.peek(), "an unknown owner gets no drop stamp")
    }

    @Test
    fun givenTheStoreFailsToLoad_whenTheClientIsKicked_thenItStillEndsAsKickedAndClearsNothing() = runBlocking<Unit> {
        val store = SlowReadStore()
        val c = client(store)
        c.joinedVia(host.open(bindHost = LOOPBACK))
        val saved = store.peek()
        store.failLoad = true
        host.kick(1)
        assertEquals(ClientStatus.Ended(EndReason.Kicked), c.ended())
        assertTrue("load failed" in store.calls, "the end's owner check read the store: ${store.calls}")
        assertEquals(saved, store.peek(), "an unknown owner's seat is not cleared")
    }

    @Test
    fun givenAKickedClient_whenTheAppCancelsWhileTheStoreLoads_thenTheSavedSeatStays() = runBlocking<Unit> {
        val store = HookStore()
        val c = client(store)
        val job = c.join(JoinCode(LOOPBACK, host.open(bindHost = LOOPBACK), Harness.SECRET, host.fingerprint!!), "Asha")
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Connected } } ?: error("not seated: ${c.status.value}")
        val saved = store.load() ?: error("no seat saved on the Welcome")
        var hookRan = false
        store.onLoad = { hookRan = true; job.cancel() } // the end's ownership read is the next load
        host.kick(1)
        assertTrue(withTimeoutOrNull(10.seconds) { job.join() } != null, "the join Job ended")
        assertTrue(hookRan, "the cancel landed inside the ownership read")
        store.onLoad = {}
        assertEquals(saved, store.load(), "a cancel during the read keeps the seat")
    }

    @Test
    fun givenANewerSeatInTheStore_whenThisClientIsKicked_thenItDoesNotClearTheNewerSeat() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val c = client(store)
        c.joinedVia(host.open(bindHost = LOOPBACK))
        store.save(otherSeat) // another client saved its seat since
        host.kick(1)
        assertEquals(ClientStatus.Ended(EndReason.Kicked), c.ended())
        assertEquals(otherSeat, store.load(), "only the seat this client saved may be cleared")
    }

    @Test
    fun givenANewerSeatInTheStore_whenThisClientsLinkDrops_thenItDoesNotOverwriteTheNewerSeat() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val relay = Relay(host.open(bindHost = LOOPBACK)).also { relays += it }
        val c = client(store)
        c.joinedVia(relay.port)
        store.save(otherSeat)
        relay.closed = true
        c.dropForTest()
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Reconnecting } } ?: error("no reconnect: ${c.status.value}")
        assertEquals(otherSeat, store.load(), "the drop stamp goes only on this client's own seat")
    }

    @Test
    fun givenOwnSeatInTheStore_whenThisClientsLinkDrops_thenItStampsTheDropTime() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val relay = Relay(host.open(bindHost = LOOPBACK)).also { relays += it }
        val c = client(store)
        c.joinedVia(relay.port)
        relay.closed = true
        c.dropForTest()
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Reconnecting } } ?: error("no reconnect: ${c.status.value}")
        assertTrue(store.load()?.droppedAtMs != null, "the client's own seat gets its drop time: ${store.load()}")
    }

    @Test
    fun givenASlowOwnerCheck_whenThisClientsLinkDrops_thenTheStampIsTheDropTime() = runBlocking<Unit> {
        val store = HookStore()
        val relay = Relay(host.open(bindHost = LOOPBACK)).also { relays += it }
        val c = client(store)
        var clock = 1_000_000L
        c.wallClock = { clock }
        c.joinedVia(relay.port)
        store.onLoad = { clock += 60_000 } // the owner read takes a minute
        relay.closed = true
        c.dropForTest()
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Reconnecting } } ?: error("no reconnect: ${c.status.value}")
        store.onLoad = {}
        assertEquals(1_000_000L, store.load()?.droppedAtMs, "the stamp is the time of the drop, not after the store wait")
    }

    @Test
    fun givenASavedSeatTheHostNoLongerHas_whenResumed_thenTheRefusalClearsThatSeat() = runBlocking<Unit> {
        val port = host.open(bindHost = LOOPBACK)
        val gone = SavedSeat(LOOPBACK, port, host.fingerprint!!, "fake", "Asha", "token-the-host-never-gave")
        val store = InMemorySeatStore().apply { save(gone) }
        val c = client(store)
        c.resume(gone)
        val end = c.ended()
        assertEquals(RefuseReason.RECONNECT_EXPIRED, (end?.reason as? EndReason.Refused)?.reason, "ended as $end")
        assertEquals(null, store.load(), "the resumed seat was this client's, so the refusal clears it")
    }

    @Test
    fun givenTheStoreHoldsTheSameTokenForAnotherRoom_whenAResumeIsRefused_thenThatRecordStays() = runBlocking<Unit> {
        val port = host.open(bindHost = LOOPBACK)
        val gone = SavedSeat(LOOPBACK, port, host.fingerprint!!, "fake", "Asha", "token-the-host-never-gave")
        val otherRoom = gone.copy(fingerprint = "another-room-key")
        val store = InMemorySeatStore().apply { save(otherRoom) }
        val c = client(store)
        c.resume(gone)
        val end = c.ended()
        assertEquals(RefuseReason.RECONNECT_EXPIRED, (end?.reason as? EndReason.Refused)?.reason, "ended as $end")
        assertEquals(otherRoom, store.load(), "a seat of another room is not this client's")
    }

    @Test
    fun givenADeclinedRequest_whenTheAppCancelsJustBeforeTheEnd_thenNoEndIsReported() = runBlocking<Unit> {
        val c = client(InMemorySeatStore()).also { it.myAddresses = { listOf("127.0.0.9") } }
        val job = c.requestJoin(ShortCode(1, host.open(bindHost = LOOPBACK)), "Asha") // no seat: nothing to clear
        val request = withTimeoutOrNull(10.seconds) { host.joinRequests.first { it.isNotEmpty() }.single() } ?: error("no request")
        var hookRan = false
        traceSink = { if (it.startsWith("joiner: ended Refused")) { hookRan = true; job.cancel() } }
        try {
            host.declineRequest(request.id, request.checkCode)
            assertTrue(withTimeoutOrNull(10.seconds) { job.join() } != null, "the join Job ended")
        } finally {
            traceSink = null
        }
        assertTrue(hookRan, "the cancel landed at the refusal's end")
        assertTrue(c.status.value !is ClientStatus.Ended, "a cancelled client reports no end: ${c.status.value}")
    }

    @Test
    fun givenAShortCodeJoin_whenTheClientIsKicked_thenItClearsItsOwnSeat() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val c = client(store).also { it.myAddresses = { listOf("127.0.0.9") } } // loopback counts as the same Wi-Fi
        c.requestJoin(ShortCode(1, host.open(bindHost = LOOPBACK)), "Asha") // no room key until the key exchange
        val request = withTimeoutOrNull(10.seconds) { host.joinRequests.first { it.isNotEmpty() }.single() } ?: error("no request")
        host.acceptRequest(request.id, request.checkCode)
        withTimeoutOrNull(10.seconds) { c.status.first { it == ClientStatus.Connected } } ?: error("not seated: ${c.status.value}")
        assertTrue(store.load() != null, "the Welcome saved the seat")
        host.kick(1)
        assertEquals(ClientStatus.Ended(EndReason.Kicked), c.ended())
        assertEquals(null, store.load(), "the seat this client saved (with the room key it learned) is cleared")
    }
}
