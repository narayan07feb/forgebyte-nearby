package com.forgebyte.nearby

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encoding.Decoder
import java.net.ConnectException
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The game throws while the host's timer plays a bot's move: the room goes on, and the app hears of the error once. */
class TimerGameErrorTest {
    @get:org.junit.Rule
    val traceRecorder = TraceRecorder()

    private val t0 = TimeSource.Monotonic.markNow()
    private val errors = Collections.synchronizedList(mutableListOf<Throwable>())
    private val traced = Collections.synchronizedList(mutableListOf<String>())
    private val tries = Collections.synchronizedList(mutableListOf<Long>()) // ms of each bot move the timer asked for
    private var botMoves: () -> Unit = {} // runs in the timer's tick, before the bot's move throws
    private var afterGameError = 1.seconds
    private var handling: () -> Unit = {} // runs in the app's handler
    private var reporting: () -> Unit = {} // runs in the app's trace sink and in its handler
    private var timerSleeps: suspend (waitMs: Long) -> Unit = {} // runs in the timer, after it read its next wait
    @Volatile private var sleeps = 0 // how often the timer went to sleep
    @Volatile private var idBug = false // the lobby cannot be made
    @Volatile private var viewBug = false // the host cannot read back its next view
    private var readingView: () -> Unit = {} // runs in the timer, before that view fails
    private var reportsOn: CoroutineDispatcher = Dispatchers.IO
    private lateinit var scope: CoroutineScope
    private lateinit var host: NearbyHost<FakeState, FakeMove, FakeView>

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        NearbyTrace.sink = null
        withTimeoutOrNull(10.seconds) { host.leave() }
        scope.cancel()
    }

    /** A host and one bot whose first moves throw [throws], one each; the host has played, so the bot is next. */
    private suspend fun hostWhoseBotThrows(vararg throws: Throwable, handler: Boolean = true, turnMs: Long = 0, thread: CoroutineDispatcher = Dispatchers.Default) {
        val left = ArrayDeque(throws.toList())
        val game = object : FakeGame(cardsEach = 6) {
            override val gameId get() = if (idBug) error("id bug") else "fake"

            override fun apply(state: FakeState, seat: Int, move: FakeMove): Result<FakeState> {
                if (seat != 0) {
                    tries += t0.elapsedNow().inWholeMilliseconds
                    botMoves()
                    left.removeFirstOrNull()?.let { throw it }
                }
                return super.apply(state, seat, move)
            }

            override val viewSerializer = object : KSerializer<FakeView> by FakeView.serializer() {
                override fun deserialize(decoder: Decoder): FakeView {
                    if (viewBug) { viewBug = false; readingView(); error("view bug") }
                    return FakeView.serializer().deserialize(decoder)
                }
            }
        }
        scope = CoroutineScope(
            SupervisorJob() + thread +
                if (handler) CoroutineExceptionHandler { _, e -> errors += e; handling(); reporting() } else EmptyCoroutineContext,
        )
        NearbyTrace.sink = { if ("game error" in it) { traced += it; reporting() } }
        host = NearbyHost(game, Harness.config(botDelayMs = 50, turnTimeoutMs = turnMs), scope)
        host.afterGameError = afterGameError
        host.reportsOn = reportsOn
        host.beforeTimerSleep = { timerSleeps(it); sleeps++ }
        host.open(bindHost = LOOPBACK)
        host.addBot()
        host.canStart.first { it }
        host.startGame(seed = 9)
        val mine = host.seqView.first { it?.view?.turn == 0 }!!
        host.move(FakeMove(mine.view.hand.first()), seenSeq = mine.seq)
    }

    /** The bot's move lands, then the host and the bot play one more round. */
    private suspend fun theGameGoesOn() {
        val mine = host.seqView.first { it!!.view.pile.size == 2 }!!
        host.move(FakeMove(mine.view.hand.first()), seenSeq = mine.seq)
        host.seqView.first { it!!.view.pile.size == 4 }
    }

    /** Keeps each report until the test runs it. */
    private class HeldReports : CoroutineDispatcher() {
        val held = ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { held += block }
        fun runAll() { while (true) (held.poll() ?: return).run() }
    }

    /** The report runs beside the timer, so a test waits for both its parts. */
    private suspend fun untilReported(n: Int) = until { errors.size == n && traced.size == n }

    private suspend fun until(what: () -> Boolean) { while (!what()) delay(5) }

    /** Only the lower bound: a slow machine makes it longer. The tests with an hour's wait show that the timer does wait. */
    private fun assertASecondBetween(tries: List<Long>) {
        tries.zipWithNext { a, b -> b - a }.forEach { assertTrue(it >= 995, "the timer waits 1 s after a throw: $tries") }
    }

    @Test
    fun givenABotMoveThatThrowsOnce_whenItIsDue_thenTheTimerPlaysItASecondLaterAndTheNextTurnsRun() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val bug = IllegalStateException("holds C1Z")
            hostWhoseBotThrows(bug)
            theGameGoesOn()
            assertASecondBetween(tries.take(2))
            untilReported(1)
            assertEquals(listOf<Throwable>(bug), errors)
            assertEquals(listOf("host: game error: IllegalStateException"), traced) // no message: it may hold a card
        }
    }

    @Test
    fun givenAMoveThatThrowsAgainAndAgain_whenTheTimerRetries_thenEachKindOfErrorIsReportedOncePerRoom() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val other = IllegalArgumentException("b")
            val first = IllegalStateException("a1")
            val reports = HeldReports().also { reportsOn = it }
            hostWhoseBotThrows(first, IllegalStateException("a2"), other, IllegalStateException("a3"))
            theGameGoesOn()
            assertASecondBetween(tries.take(5))
            reports.runAll()
            assertEquals(listOf(first, other), errors)
            assertEquals(2, traced.size, "$traced")
        }
    }

    @Test // a game call's own cancellation (a timeout inside the bot) is an error like any other: the room is still open
    fun givenABotMoveThatThrowsACancellation_whenTheRoomIsOpen_thenTheTimerGoesOn() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            hostWhoseBotThrows(CancellationException("the bot gave up"))
            theGameGoesOn()
            untilReported(1)
        }
    }

    @Test
    fun givenAnAppWithoutAHandler_whenABotMoveThrows_thenTheTimerGoesOn() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            hostWhoseBotThrows(IllegalStateException("a"), handler = false)
            theGameGoesOn()
            until { traced.size == 1 }
        }
    }

    @Test
    fun givenTheTimerWaitsAfterAThrow_whenTheHostLeaves_thenTheTimerEndsAndReportsNothingMore() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            afterGameError = 1.hours
            val resting = CompletableDeferred<Unit>()
            timerSleeps = { if (it > 1_000) resting.complete(Unit) } // only the wait after a throw is longer than a second
            hostWhoseBotThrows(*Array(5) { IllegalStateException("a") })
            resting.await()
            host.leave()
            while (!host.jobsDoneForTest()) delay(10)
            untilReported(1)
            assertEquals(listOf(1, 1), listOf(tries.size, errors.size))
        }
    }

    @Test
    fun givenAHandlerThatDoesNotReturn_whenABotMoveThrows_thenTheGameGoesOn() = runBlocking<Unit> {
        val release = CountDownLatch(1)
        try {
            withTimeout(20.seconds) {
                val inHandler = CompletableDeferred<Unit>()
                handling = { inHandler.complete(Unit); release.await() }
                hostWhoseBotThrows(IllegalStateException("a"))
                inHandler.await()
                theGameGoesOn()
                untilReported(1) // the trace line does not wait for the handler
            }
        } finally {
            release.countDown()
        }
    }

    @Test // the call that met the error goes on, and the timer's own next try may go well: the app must still hear of it
    fun givenAnotherCallMeetsTheError_whenTheNextTryGoesWell_thenItIsReportedAndTheRestIsOver() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            assertEquals(1.seconds, NearbyHost(FakeGame(), Harness.config(), this).afterGameError, "the wait in an app")
            afterGameError = 1.hours
            val first = IllegalStateException("a")
            val second = IllegalArgumentException("b")
            hostWhoseBotThrows(first, second)
            untilReported(1)
            host.kick(99) // changes nothing, but plays what is due first: the second throw
            untilReported(2)
            assertEquals(setOf<Throwable>(first, second), errors.toSet())
            host.kick(99) // and now it goes well: the bot's next move must not wait for the hour
            theGameGoesOn()
        }
    }

    @Test // two room calls in one hold of the lock, each with its own error
    fun givenAPauseAndAResumeThatWait_whenEachMeetsAnotherError_thenBothAreReported() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            afterGameError = 1.hours
            val waiting = CompletableDeferred<Unit>()
            timerSleeps = { if (it > 1_000) { waiting.complete(Unit); awaitCancellation() } } // the timer stays out of it
            hostWhoseBotThrows(IllegalStateException("a"), IllegalArgumentException("b"), UnsupportedOperationException("c"))
            waiting.await()
            launch(start = CoroutineStart.UNDISPATCHED) { host.pause { coroutineContext[Job]!!.cancel(); yield() } }.join()
            host.resume() // applies both: the pause meets b, then the call after the resume meets c
            untilReported(3)
        }
    }

    @Test
    fun givenWorkThatStillThrows_whenTheAppGoesAwayAndComesBack_thenNeitherCallThrows() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            afterGameError = 1.hours
            hostWhoseBotThrows(*Array(9) { IllegalStateException("a") })
            untilReported(1)
            host.kick(99) // tries it again, and wakes the timer, which must not
            val n = sleeps
            until { sleeps >= n + 2 }
            assertEquals(2, tries.size)
            host.pause()
            assertFalse(host.lobby.value.seats[0].connected)
            host.resume()
            assertTrue(host.lobby.value.seats[0].connected)
        }
    }

    @Test
    fun givenAnErrorOfAnAnonymousClass_whenABotMoveThrows_thenTheTraceNamesItWithoutItsMessage() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            hostWhoseBotThrows(object : RuntimeException("holds C1Z") {})
            untilReported(1)
            assertTrue("TimerGameErrorTest" in traced.single() && "C1Z" !in traced.single(), "$traced")
        }
    }

    @Test
    fun givenAViewTheHostCannotReadBack_whenTheTimerPlaysABotMove_thenItIsReportedAndTheTimerGoesOn() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            botMoves = { botMoves = {}; viewBug = true }
            hostWhoseBotThrows(turnMs = 60_000)
            untilReported(1)
            assertEquals("view bug", errors.single().message)
            host.pause(); host.resume() // with a turn clock, this sends every view again
            theGameGoesOn()
        }
    }

    @Test
    fun givenAViewTheHostCannotReadBack_whenTheHostLeavesAtThatMoment_thenItIsStillReported() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            botMoves = { viewBug = true }
            // On one thread the order is fixed: the leave waits for the room lock, gets it before the timer does, and ends the timer.
            val thread = Dispatchers.Default.limitedParallelism(1)
            readingView = { launch(thread, CoroutineStart.UNDISPATCHED) { host.leave() } }
            hostWhoseBotThrows(thread = thread)
            untilReported(1)
            until { host.jobsDoneForTest() }
            assertEquals("view bug", errors.single().message)
        }
    }

    @Test // cancelled inside the tick itself: in the game's own call, and where the timer catches what the host cannot read
    fun givenTheAppsScopeEndsDuringATick_whenTheTickThrows_thenTheTimerEndsAndNothingIsReported() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val reports = HeldReports().also { reportsOn = it }
            for (inView in listOf(false, true)) {
                tries.clear()
                botMoves = { viewBug = inView; scope.cancel() }
                if (inView) hostWhoseBotThrows() else hostWhoseBotThrows(IllegalStateException("a"))
                until { tries.isNotEmpty() && host.jobsDoneForTest() }
                host.leave()
                reports.runAll()
                assertEquals(emptyList<Any>(), errors + traced)
            }
        }
    }

    @Test
    fun givenAReportThatWaitsForAThread_whenTheAppsScopeEnds_thenTheAppStillHearsOfTheError() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            afterGameError = 1.hours
            val reports = HeldReports().also { reportsOn = it }
            timerSleeps = { if (it > 1_000) scope.cancel() }
            hostWhoseBotThrows(IllegalStateException("a"))
            until { host.jobsDoneForTest() }
            assertEquals(0, errors.size)
            reports.runAll()
            assertEquals(listOf(1, 1), listOf(errors.size, traced.size))
        }
    }

    @Test // whichever call comes next applies a pause, so its error must not cost that call
    fun givenAGameThatThrowsInThePauseItself_whenTheHostPauses_thenTheCallDoesNotThrowAndTheErrorIsReported() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val parked = CompletableDeferred<Unit>()
            var park = false
            timerSleeps = { if (park) { parked.complete(Unit); awaitCancellation() } } // the pause must come from its own caller
            hostWhoseBotThrows()
            host.seqView.first { it!!.view.pile.size == 2 }
            park = true
            host.kick(99) // wakes the timer
            parked.await()
            idBug = true
            host.pause()
            untilReported(1)
            assertEquals("id bug", errors.single().message)
        }
    }

    @Test
    fun givenASinkAndAHandlerThatThrow_whenABotMoveThrows_thenBothAreCalledAndTheTimerGoesOn() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            reporting = { error("the app's own bug") }
            NearbyTrace.sink = { reporting() }
            trace("a line from the room itself") // must not throw here
            val bug = IllegalStateException("a")
            hostWhoseBotThrows(bug)
            theGameGoesOn()
            untilReported(1)
            assertEquals(listOf<Throwable>(bug), errors) // and not the sink's own error
        }
    }

    @Test // the pause has no other caller left to apply it: the rest after an error must not hold it back
    fun givenTheTimerRestsAfterAThrow_whenAPauseCallerIsCancelledBeforeTheRoomLock_thenTheTimerAppliesItBeforeTheRestEnds() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            afterGameError = 1.hours // only the pause can end this rest
            val paused = CompletableDeferred<Unit>()
            timerSleeps = { wait ->
                if (wait > 1_000 && paused.complete(Unit)) {
                    coroutineScope {
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            host.pause { coroutineContext[Job]!!.cancel(); yield() } // throws: this caller never takes the lock
                        }
                    }
                }
            }
            hostWhoseBotThrows(IllegalStateException("a"))
            paused.await()
            host.lobby.first { !it.seats[0].connected }
        }
    }

    @Test
    fun givenAnOpenRoom_whenOpenIsCalledAgain_thenItReturnsTheSamePortAndStartsNoSecondServer() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            hostWhoseBotThrows()
            var starts = 0
            host.afterServerStart = { starts++ }
            val port = host.open(bindHost = LOOPBACK)
            assertEquals(port, host.open(bindHost = LOOPBACK))
            assertEquals(0, starts)
            host.leave()
            assertFailsWith<ConnectException> { Socket(LOOPBACK, port).close() }
        }
    }

    @Test
    fun givenAViewTheHostCannotReadBack_whenTheHostMoves_thenTheJoinerStillSeesTheMove() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            var bug = false
            val game = object : FakeGame() {
                override val viewSerializer = object : KSerializer<FakeView> by FakeView.serializer() {
                    override fun deserialize(decoder: Decoder) = if (bug) error("game bug") else FakeView.serializer().deserialize(decoder)
                }
            }
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            host = NearbyHost(game, Harness.config(), scope)
            val port = host.open(bindHost = LOOPBACK)
            val plain = FakeGame()
            val joiner = NearbyClient(plain.gameId, Harness.GAME_VERSION, plain.moveSerializer, plain.viewSerializer, scope, seatStore = InMemorySeatStore())
            joiner.join(JoinCode(LOOPBACK, port, Harness.SECRET, host.joinCodes(port).first().fingerprint), "a")
            joiner.status.first { it == ClientStatus.Connected }
            joiner.ready(true)
            host.canStart.first { it }
            host.startGame(seed = 3)
            val mine = host.seqView.value!!
            bug = true
            host.move(FakeMove(mine.view.hand.first()), mine.seq) // the move stands, so the caller gets no error
            joiner.view.first { it?.pile?.size == 1 }
            bug = false
            joiner.seqView.value!!.let { joiner.move(FakeMove(it.view.hand.first()), it.seq) }
            host.view.first { it!!.pile.size == 2 } // and the host's screen has caught up
        }
    }
}
