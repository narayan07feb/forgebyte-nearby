package com.forgebyte.nearby

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.util.Collections
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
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
    private var reporting: () -> Unit = {} // runs in the app's trace sink and in its handler
    private var timerSleeps: suspend (waitMs: Long) -> Unit = {} // runs in the timer, after it read its next wait
    private var timerTicked: suspend (woken: Boolean) -> Unit = {}
    private lateinit var scope: CoroutineScope
    private lateinit var host: NearbyHost<FakeState, FakeMove, FakeView>

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        traceSink = null
        withTimeoutOrNull(10.seconds) { host.leave() }
        scope.cancel()
    }

    /** A host and one bot whose first moves throw [throws], one each; the host has played, so the bot is next. */
    private suspend fun hostWhoseBotThrows(vararg throws: Throwable, handler: Boolean = true, opens: Int = 1) {
        val left = ArrayDeque(throws.toList())
        val game = object : FakeGame(cardsEach = 6) {
            override fun apply(state: FakeState, seat: Int, move: FakeMove): Result<FakeState> {
                if (seat != 0) {
                    tries += t0.elapsedNow().inWholeMilliseconds
                    botMoves()
                    left.removeFirstOrNull()?.let { throw it }
                }
                return super.apply(state, seat, move)
            }
        }
        scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default +
                if (handler) CoroutineExceptionHandler { _, e -> errors += e; reporting() } else EmptyCoroutineContext,
        )
        traceSink = { if ("game error" in it) { traced += it; reporting() } }
        host = NearbyHost(game, Harness.config(botDelayMs = 50), scope)
        host.beforeTimerSleep = timerSleeps
        host.afterTimerTick = timerTicked
        repeat(opens) { host.open(bindHost = LOOPBACK) }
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

    private fun assertASecondBetween(tries: List<Long>) =
        tries.zipWithNext { a, b -> b - a }.forEach { assertTrue(it >= 995, "the timer waits 1 s after a throw: $tries") }

    @Test
    fun givenABotMoveThatThrowsOnce_whenItIsDue_thenTheTimerPlaysItASecondLaterAndTheNextTurnsRun() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val bug = IllegalStateException("holds C1Z")
            hostWhoseBotThrows(bug)
            theGameGoesOn()
            assertASecondBetween(tries.take(2))
            assertEquals(listOf<Throwable>(bug), errors)
            assertEquals(listOf("host: game error in the timer: IllegalStateException"), traced) // no message: it may hold a card
        }
    }

    @Test
    fun givenAMoveThatThrowsAgainAndAgain_whenTheTimerRetries_thenEachKindOfErrorIsReportedOncePerRoom() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val other = IllegalArgumentException("b")
            val first = IllegalStateException("a1")
            hostWhoseBotThrows(first, IllegalStateException("a2"), other, IllegalStateException("a3"))
            theGameGoesOn()
            assertASecondBetween(tries.take(5))
            assertEquals(listOf(first, other), errors)
            assertEquals(2, traced.size, "$traced")
        }
    }

    @Test // a game call's own cancellation (a timeout inside the bot) is an error like any other: the room is still open
    fun givenABotMoveThatThrowsACancellation_whenTheRoomIsOpen_thenTheTimerGoesOn() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            hostWhoseBotThrows(CancellationException("the bot gave up"))
            theGameGoesOn()
            assertEquals(1, errors.size)
        }
    }

    @Test
    fun givenAnAppWithoutAHandler_whenABotMoveThrows_thenTheTimerGoesOn() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            hostWhoseBotThrows(IllegalStateException("a"), handler = false)
            theGameGoesOn()
            assertEquals(1, traced.size)
        }
    }

    @Test
    fun givenTheTimerWaitsAfterAThrow_whenTheHostLeaves_thenTheTimerEndsAndReportsNothingMore() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val resting = CompletableDeferred<Unit>()
            timerSleeps = { if (errors.isNotEmpty()) resting.complete(Unit) }
            hostWhoseBotThrows(*Array(5) { IllegalStateException("a") })
            resting.await()
            host.leave()
            while (!host.jobsDoneForTest()) delay(10)
            assertEquals(1, errors.size, "leaving is not an error: $errors")
        }
    }

    @Test // cancelled inside the tick itself, where the cancel comes out of the same catch as a game error
    fun givenTheAppsScopeEndsDuringATick_whenTheTickThrows_thenTheTimerEndsAndNothingIsReported() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            botMoves = { scope.cancel() }
            hostWhoseBotThrows(IllegalStateException("a"))
            while (tries.isEmpty()) delay(5)
            while (!host.jobsDoneForTest()) delay(10)
            assertEquals(emptyList<Throwable>(), errors)
            assertEquals(emptyList<String>(), traced)
        }
    }

    @Test
    fun givenASinkAndAHandlerThatThrow_whenABotMoveThrows_thenBothAreCalledAndTheTimerGoesOn() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            reporting = { error("the app's own bug") }
            hostWhoseBotThrows(IllegalStateException("a"))
            theGameGoesOn()
            assertEquals(1, traced.size)
            assertEquals(1, errors.size)
        }
    }

    @Test // the pause has no other caller left to apply it: the rest after an error must not hold it back
    fun givenTheTimerRestsAfterAThrow_whenAPauseCallerIsCancelledBeforeTheRoomLock_thenTheTimerAppliesItBeforeTheRestEnds() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            val rest = CompletableDeferred<Long>()
            val afterPause = CompletableDeferred<Boolean>()
            timerSleeps = { wait ->
                if (errors.isNotEmpty() && rest.complete(wait)) {
                    coroutineScope {
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            host.pause { coroutineContext[Job]!!.cancel(); yield() } // throws: this caller never takes the lock
                        }
                    }
                }
            }
            timerTicked = { if (rest.isCompleted) afterPause.complete(it) }
            hostWhoseBotThrows(IllegalStateException("a"))
            assertTrue(rest.await() > 0, "the timer did not rest after the throw")
            assertTrue(afterPause.await(), "the pause's signal did not end the rest")
            assertFalse(host.lobby.value.seats[0].connected, "the pause is applied")
        }
    }

    @Test
    fun givenOpenWasCalledTwice_whenAMoveThrowsAgainAndAgain_thenOneTimerRetriesIt() = runBlocking<Unit> {
        withTimeout(20.seconds) {
            hostWhoseBotThrows(IllegalStateException("a1"), IllegalStateException("a2"), IllegalStateException("a3"), opens = 2)
            theGameGoesOn()
            assertASecondBetween(tries.take(4))
            assertEquals(1, errors.size)
        }
    }
}
