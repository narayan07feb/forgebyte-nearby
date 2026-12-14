package com.forgebyte.nearby

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
    @Volatile private var hostMoves: () -> Unit = {} // runs inside the game's apply for the host's move, under the room lock
    @Volatile private var timerSleeps: suspend () -> Unit = {} // runs in the timer, after it read its next wait
    private lateinit var scope: CoroutineScope
    private lateinit var host: NearbyHost<FakeState, FakeMove, FakeView>

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        traceSink = null
        withTimeoutOrNull(10.seconds) { host.leave() }
        scope.cancel()
    }

    /** A host and one bot whose first moves throw [throws], one each; the host has played, so the bot is next. */
    private suspend fun hostWhoseBotThrows(vararg throws: Throwable, handler: Boolean = true) {
        val left = ArrayDeque(throws.toList())
        val game = object : FakeGame(cardsEach = 6) {
            override fun apply(state: FakeState, seat: Int, move: FakeMove): Result<FakeState> {
                if (seat == 0) hostMoves() else {
                    tries += t0.elapsedNow().inWholeMilliseconds
                    left.removeFirstOrNull()?.let { throw it }
                }
                return super.apply(state, seat, move)
            }
        }
        scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default +
                if (handler) CoroutineExceptionHandler { _, e -> errors += e } else EmptyCoroutineContext,
        )
        traceSink = { if ("game error" in it) traced += it }
        host = NearbyHost(game, Harness.config(botDelayMs = 50), scope)
        host.beforeTimerSleep = { timerSleeps() }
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
            hostWhoseBotThrows(*Array(5) { IllegalStateException("a") })
            while (tries.isEmpty()) delay(5)
            host.leave()
            val seen = tries.size
            delay(1_300)
            assertEquals(seen, tries.size, "no bot move after the host left")
            assertEquals(1, errors.size, "leaving is not an error: $errors")
        }
    }

    @Test // cancelled inside the tick itself: the timer waits for the room lock, which a slow host move holds
    fun givenTheTimerWaitsForTheRoom_whenTheAppsScopeEnds_thenThatIsNotReportedAsAGameError() = runBlocking<Unit> {
        val inMove = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            withTimeout(20.seconds) {
                hostWhoseBotThrows()
                val mine = host.seqView.first { it!!.view.pile.size == 2 }!!
                hostMoves = { inMove.complete(Unit); release.await() }
                timerSleeps = {
                    if (!inMove.isCompleted) {
                        this@runBlocking.launch(Dispatchers.IO) { host.move(FakeMove(mine.view.hand.first()), seenSeq = mine.seq) }
                        inMove.await()
                    }
                }
                inMove.await()
                delay(1_300) // the timer sleeps a second at most, then waits for the room
                scope.cancel()
                scope.coroutineContext.job.join()
                assertEquals(emptyList<Throwable>(), errors)
                assertEquals(emptyList<String>(), traced)
            }
        } finally {
            release.countDown()
        }
    }
}
