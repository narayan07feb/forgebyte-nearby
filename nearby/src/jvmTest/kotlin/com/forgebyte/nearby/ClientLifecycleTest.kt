package com.forgebyte.nearby

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** How a joiner is torn down by the app: the seat stays and the HTTP client is closed. */
class ClientLifecycleTest {
    @get:org.junit.Rule
    val traceRecorder = TraceRecorder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val host = NearbyHost(FakeGame(), Harness.config(), scope)

    @AfterTest
    fun tearDown() = runBlocking {
        scope.cancel() // first: leave() cannot be cut by a timeout, so nothing of a failed test may still hold it up
        host.leave()
    }

    private fun client(store: SeatStore, on: CoroutineScope = scope) =
        NearbyClient("fake", Harness.GAME_VERSION, FakeMove.serializer(), FakeView.serializer(), on, seatStore = store)

    private suspend fun NearbyClient<FakeMove, FakeView>.joinedVia(port: Int): kotlinx.coroutines.Job {
        val job = join(JoinCode(LOOPBACK, port, Harness.SECRET, host.fingerprint!!), "Asha")
        assertEquals(ClientStatus.Connected, withTimeoutOrNull(10.seconds) { status.first { it == ClientStatus.Connected } })
        return job
    }

    @Test
    fun givenSeated_whenTheAppCancelsTheJoinJob_thenTheHostKeepsTheSeatAndTheSavedSeatStays() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val c = client(store)
        val job = c.joinedVia(host.open(bindHost = LOOPBACK))
        val saved = store.load() ?: error("no seat saved on the Welcome")
        assertTrue(withTimeoutOrNull(10.seconds) { job.cancelAndJoin() } != null, "the teardown finished")
        val lobby = withTimeoutOrNull(10.seconds) { host.lobby.first { it.seats.size == 2 && !it.seats[1].connected } }
        assertEquals(listOf("Host", "Asha"), lobby?.seats?.map { it.name }, "the host saw the link drop and kept the seat")
        assertEquals(saved, store.load(), "the seat stays for resume()")
        assertTrue(withTimeoutOrNull(5.seconds) { c.httpClosed.join() } != null, "the HTTP client is closed")
    }

    @Test
    fun givenAKickedClient_whenTheAppCancelsJustBeforeTheClear_thenTheSavedSeatStays() = runBlocking<Unit> {
        val store = InMemorySeatStore()
        val job = client(store).joinedVia(host.open(bindHost = LOOPBACK))
        val saved = store.load() ?: error("no seat saved on the Welcome")
        // The last line before the clear: a cancel here meets no suspension point, so only the check stops the clear.
        var hookRan = false
        traceSink = { if (it == "joiner: ended ${EndReason.Kicked}") { hookRan = true; job.cancel() } }
        try {
            host.kick(1)
            assertTrue(withTimeoutOrNull(10.seconds) { job.join() } != null, "the join Job ended")
        } finally {
            traceSink = null
        }
        assertTrue(hookRan, "the cancel landed at the kick's end, just before the clear")
        assertEquals(saved, store.load(), "a cancelled client keeps its seat")
    }

    @Test
    fun givenNoLocalAddress_whenAShortCodeJoinEnds_thenTheClientIsClosed() = runBlocking<Unit> {
        val c = client(InMemorySeatStore())
        c.myAddresses = { emptyList() }
        c.requestJoin(ShortCode.of("192.0.2.7", 4000)!!, "Asha").join() // a documentation address, never reached
        assertEquals(ClientStatus.Ended(EndReason.Unreachable), c.status.value)
        assertTrue(withTimeoutOrNull(5.seconds) { c.httpClosed.join() } != null, "the HTTP client is closed")
    }

    @Test
    fun givenACancelledScope_whenAShortCodeJoinHasNoAddress_thenTheClientIsStillClosed() = runBlocking<Unit> {
        val c = client(InMemorySeatStore(), CoroutineScope(kotlinx.coroutines.Job().apply { cancel() }))
        c.myAddresses = { emptyList() }
        c.requestJoin(ShortCode.of("192.0.2.7", 4000)!!, "Asha").join() // the Job's body never runs
        assertTrue(withTimeoutOrNull(5.seconds) { c.httpClosed.join() } != null, "the HTTP client is closed")
    }

    @Test
    fun givenAnExpiredSavedSeat_whenResumeEnds_thenAJoinOnTheSameClientStillConnects() = runBlocking<Unit> {
        val expired = SavedSeat(LOOPBACK, 1, "fp", "fake", "Asha", "old-token", droppedAtMs = 0)
        val c = client(InMemorySeatStore().apply { save(expired) })
        c.wallClock = { 100 * 60_000L }
        c.resume(expired).join() // too old to try: ends at once and sends nothing
        assertEquals(ClientStatus.Ended(EndReason.Unreachable), c.status.value)
        c.joinedVia(host.open(bindHost = LOOPBACK)) // the app falls back to a fresh join on the same client
    }
}
