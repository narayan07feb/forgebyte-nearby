package com.forgebyte.nearby

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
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
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port: Int = server.localPort
        @Volatile var closed = false
        private val sockets = java.util.Collections.synchronizedList(mutableListOf<Socket>())

        init {
            thread(isDaemon = true) {
                while (true) {
                    val joiner = runCatching { server.accept() }.getOrNull() ?: break
                    if (closed) { runCatching { joiner.close() }; continue }
                    val toHost = Socket(InetAddress.getLoopbackAddress(), target)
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
