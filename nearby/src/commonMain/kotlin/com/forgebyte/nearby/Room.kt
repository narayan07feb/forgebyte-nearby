package com.forgebyte.nearby

/** The connection id the host's own seat uses. The transport delivers these messages on the host phone itself. */
public const val HOST_CONN: String = "host"

public class RoomConfig(
    /**
     * The room's label in the discovery advert. It goes unencrypted to every device on the local network: never put
     * a player name here; use a neutral label such as the game name and a short random word.
     */
    public val roomName: String,
    public val hostName: String,
    public val gameVersion: Int,
    /**
     * The secret in the full join code ([JoinCode], QR or typed). Anyone who has the full code gets a seat with no host
     * approval and no check code, until the game starts or the room is full, unless [approveCodeJoins] is true. Make it
     * with a secure random source, and share the code only in person or by QR.
     */
    public val roomSecret: String,
    public val maxSeats: Int,
    public val minSeats: Int = 2,
    public val reconnectWindowMs: Long = 60_000,
    /** A join request the host has not answered by then is refused. */
    public val requestTimeoutMs: Long = 60_000,
    /** More open requests than this are refused straight away, so a flood cannot fill the host's screen. */
    public val maxPendingRequests: Int = 4,
    /** Bots play one move at a time, this far apart, so everyone sees each move (owner, 2026-11-03). 0: all at once. */
    public val botDelayMs: Long = 1_000,
    /**
     * A player (or the host) who has not moved this long after their turn began gets their seat's bot move played by
     * the host, like the online games' turn timer (owner, 2026-11-03). 0: no timer.
     */
    public val turnTimeoutMs: Long = 30_000,
    /**
     * When true, a joiner who has the full join code (QR or typed, [roomSecret] included) also waits for the host: the
     * join goes to [NearbyHost.joinRequests] with its check code, like a room found nearby, and the host accepts or
     * declines it. A wrong code is still refused at once, and the code still pins the room's key.
     *
     * When false (the default), the full code seats the joiner straight away, with no host step, until the game starts
     * or the room is full. Use true when the code may travel beyond the table (a photo of the QR, a forwarded message).
     * Short codes ([ShortCode]) and rooms found nearby always wait for the host, whatever this is.
     */
    public val approveCodeJoins: Boolean = false,
) {
    init {
        require(minSeats in 1..maxSeats) { "need 1 <= minSeats <= maxSeats" }
    }
}

/**
 * Someone asking to join. The host's screen shows [checkCode] next to the name; the joiner's screen shows its own.
 * Accept only when they match: a different code means someone on the network sits between the two phones.
 *
 * A retry of the same join can move the request to a new connection with a new [checkCode] under the same [id]. Answer
 * with both values from the same [JoinRequest] (`acceptRequest(id, checkCode)`), so an answer for the code the host
 * compared never reaches a connection whose code it did not see. (A retry that shows a code the request showed before
 * is dropped; a later try is a new request with a new id. An empty code, a Room with no secure channel, checks nothing.)
 */
public data class JoinRequest(val id: Int, val name: String, val checkCode: String)

/** What the transport must do after a room call: send a message to a connection, or close it. */
public sealed interface RoomOutput {
    public data class Send(val conn: String, val msg: HostMsg) : RoomOutput
    public data class Close(val conn: String) : RoomOutput
}

/**
 * The room on the host phone: seats, lobby, the game state and the referee. Pure logic, no sockets: the transport
 * passes in what arrived and carries out the returned [RoomOutput]s. Not thread safe; call it from one coroutine.
 *
 * Seat 0 is the host. In the lobby a seat that leaves, is kicked or stays dropped past the reconnect window is
 * removed; once the game started, a host bot takes that seat over so the game can go on.
 *
 * Three ways in: a hello with the room code (QR or typed) takes a seat at once (or waits for the host, with
 * [RoomConfig.approveCodeJoins]); a hello with a reconnect token takes back that seat; a hello with neither is a join
 * request (name only) that waits for the host's answer.
 */
public class Room<S, M, V>(
    private val game: NearbyGame<S, M, V>,
    private val config: RoomConfig,
    private val clock: () -> Long,
    private val newToken: () -> String = ::secureToken,
    /** The check code of a connection's encrypted channel, shown with its join request. */
    private val checkCodeOf: (conn: String) -> String = { "" },
) {
    private data class Seat(
        var name: String,
        var kind: SeatKind,
        var conn: String?,
        var token: String? = null,
        var ready: Boolean = kind != SeatKind.PLAYER,
        var droppedAt: Long? = null,
        /** A bot plays this seat for a player who dropped past the reconnect window; the token still brings them back. */
        var takenOver: Boolean = false,
        /** The joiner's join id, so a retry that never got its Welcome finds this seat again. */
        var joinId: String? = null,
        /** The token the joiner came back with. Its Welcome can be lost, so this stays good until the joiner speaks. */
        var heldToken: String? = null,
    )

    private data class Pending(
        val id: Int,
        var conn: String,
        val name: String,
        var at: Long,
        var checkCode: String,
        val joinId: String?,
        /** Every code this request has shown; a retry must not show one again under the same id. */
        val shownCodes: MutableSet<String> = mutableSetOf(checkCode),
    )

    private val seats = mutableListOf(Seat(cleanName(config.hostName, 0), SeatKind.HOST, HOST_CONN))
    private val pending = mutableListOf<Pending>()
    private var nextRequest = 1
    private var out = mutableListOf<RoomOutput>()
    private var seq = 0
    private var gameSeq = 0 // the seq of the last game change; a view resent for the clock alone does not move it

    // What is due in a game: the bots' planned move at [botAt] (chosen once, against the current state), and the
    // human [turnSeat]'s deadline. Both can run at once (a bot may plan a catch during a human's turn).
    private var plan: BotMove<M>? = null
    private var botAt: Long? = null
    private var turnSeat: Int? = null
    private var turnDeadline: Long? = null

    public var phase: Phase = Phase.LOBBY
        private set

    internal var state: S? = null
        private set

    public val seatCount: Int get() = seats.size

    /** Join requests waiting for the host, oldest first. */
    public val joinRequests: List<JoinRequest> get() = pending.map { JoinRequest(it.id, it.name, it.checkCode) }

    /**
     * When the room next needs a [tick]: a bot move, a turn deadline, a reconnect window or a join request running
     * out. Null when nothing is waiting. The transport sleeps until then.
     */
    public val nextWakeAt: Long?
        get() = if (isPaused) null else (listOfNotNull(botAt, turnDeadline) +
            seats.mapNotNull { s -> s.droppedAt?.let { it + config.reconnectWindowMs } } +
            pending.map { it.at + config.requestTimeoutMs }).minOrNull()

    /** The room as the host sees it. */
    public val hostLobby: Lobby get() = lobbyFor(0)

    /** Every human joiner is connected and ready, and there are enough seats. */
    public val canStart: Boolean
        get() = phase == Phase.LOBBY && seats.size >= config.minSeats &&
            seats.all { it.kind != SeatKind.PLAYER || (it.ready && it.conn != null) }

    public fun onMessage(conn: String, msg: ClientMsg): List<RoomOutput> = step {
        val seat = seatOf(conn)
        // Any message after the Hello proves this connection got its Welcome: the older credentials are no longer needed.
        if (seat != null && msg !is ClientMsg.Hello) seats[seat].apply { joinId = null; heldToken = null }
        when {
            msg is ClientMsg.Hello -> if (seat == null && pending.none { it.conn == conn }) hello(conn, msg)
            // A joiner who leaves while the host is still deciding: the request goes, so a late Accept cannot seat it.
            seat == null && msg is ClientMsg.Leave -> if (pending.removeAll { it.conn == conn }) out += RoomOutput.Close(conn)
            seat == null -> Unit // nothing but hello before a seat is given
            msg is ClientMsg.Ready -> if (phase == Phase.LOBBY) {
                seats[seat].ready = msg.ready
                broadcastLobby()
            }
            msg is ClientMsg.Move -> remoteMove(seat, msg)
            msg is ClientMsg.Leave -> {
                out += RoomOutput.Close(conn)
                drop(seat)
            }
        }
    }

    public fun onDisconnect(conn: String): List<RoomOutput> = step {
        pending.removeAll { it.conn == conn }
        val seat = seatOf(conn) ?: return@step
        seats[seat].conn = null
        seats[seat].droppedAt = clock()
        broadcastLobby()
    }

    /**
     * Call about once a second so dropped seats past the reconnect window are freed or taken over by a bot. When a game
     * call in the due work throws, the room stays as it was, the work stays due and the error comes out here.
     */
    public fun tick(): List<RoomOutput> {
        out = mutableListOf()
        if (phase != Phase.CLOSED) undoOnError(::playDue)?.let { throw it }
        return out
    }

    /** [tick] for the host: an error in the due work goes to [afterDueWork] and not to the caller. */
    internal fun playDueWork(): List<RoomOutput> = step {}

    /** Told what the game threw in a room call's due work ([tick]'s apart), or null once a call stands whose due work went well. */
    internal var afterDueWork: (Throwable?) -> Unit = {}

    /** Told what the game threw when it could not make the views after a [pause] or [resume], which stands all the same. */
    internal var onViewError: (Throwable) -> Unit = {}

    /** True between [pause] and [resume]. */
    public val isPaused: Boolean get() = pausedAt != null
    private var pausedAt: Long? = null

    /**
     * The time for what a room call starts or shows after its due work: a new turn's deadline, a planned bot move, a join
     * request, a countdown. The host sets it apart from [clock], which it holds still for the whole call: a slow game
     * call inside a room call must not eat a new turn's time. The host's clock also knows a resume this room has not
     * got yet, so it is asked while paused too. Null (a room used directly): [clock], standing still at the pause.
     */
    internal var liveClock: (() -> Long)? = null

    /**
     * The room's time for what starts now. Without [liveClock] it stands still at the pause, so a clock set while paused
     * starts there and [resume] shifts it; the host's [liveClock] stands still by itself while the app is away.
     */
    private fun roomNow() = liveClock?.invoke() ?: pausedAt ?: clock()

    /**
     * Every seat's view again, so each screen's countdown follows a pause or resume; a client keeps only a newer seq. A
     * game that cannot make the views does not undo the pause or resume: the countdown follows with the next view.
     */
    private fun resendTurnClock() {
        if (turnDeadline != null) undoOnError(::resendViews)?.let(onViewError)
    }

    private fun resendViews() {
        seq++
        seats.indices.forEach(::sendView)
    }

    /**
     * The host's app went to the background or its screen turned off (ceo, 16 Nov 2026): the whole room clock stops.
     * No joiner is freed or put to a bot, no turn runs out, no bot moves and no join request times out while the host
     * itself is away, and joiners see the host's seat as not connected. Views sent while paused carry no turn clock, so
     * no screen counts down. A turn, a bot move planned with a bot delay or a join request that starts while paused gets
     * its full time from the [resume].
     */
    public fun pause(): List<RoomOutput> = step {
        if (isPaused) return@step
        pausedAt = clock()
        resendTurnClock()
        broadcastLobby()
    }

    /**
     * The host is back: the turn deadline, a planned bot move and each join request keep the time they had left, and
     * every away seat gets a fresh full reconnect window from now. While a turn clock runs, every seat gets its view
     * again with the time left; a clock already run out gets no countdown, and the next room call plays it. Without a
     * [pause] it only does what any room call does first: the work already due.
     */
    public fun resume(): List<RoomOutput> = step {
        val at = pausedAt ?: return@step
        val now = clock()
        val paused = now - at
        pausedAt = null
        turnDeadline = turnDeadline?.plus(paused)
        botAt = botAt?.plus(paused)
        pending.forEach { it.at += paused }
        seats.forEach { if (it.droppedAt != null) it.droppedAt = now }
        resendTurnClock()
        broadcastLobby()
    }

    public fun addBot(): List<RoomOutput> = step {
        if (phase != Phase.LOBBY || seats.size >= config.maxSeats) return@step
        seats += Seat("Bot ${seats.count { it.kind == SeatKind.BOT } + 1}", SeatKind.BOT, null)
        broadcastLobby()
    }

    public fun kick(seat: Int): List<RoomOutput> = step {
        if (seat !in 1 until seats.size) return@step
        seats[seat].conn?.let { out += RoomOutput.Send(it, HostMsg.Kicked); out += RoomOutput.Close(it) }
        drop(seat)
    }

    /**
     * Accepts request [id] only while it still shows [checkCode], the code the host compared; otherwise it answers
     * nothing. Like every room call it first times out old requests (not while [isPaused]).
     */
    public fun acceptRequest(id: Int, checkCode: String): List<RoomOutput> = answerRequest(id, checkCode, accept = true).first

    /** Declines request [id] only while it still shows [checkCode]; see [acceptRequest]. */
    public fun declineRequest(id: Int, checkCode: String): List<RoomOutput> = answerRequest(id, checkCode, accept = false).first

    /** The outputs, and whether this call took request [id] showing [checkCode] off the list. */
    internal fun answerRequest(id: Int, checkCode: String, accept: Boolean): Pair<List<RoomOutput>, Boolean> {
        var took = false
        val outputs = step {
            val p = pending.find { it.id == id && it.checkCode == checkCode } ?: return@step
            pending.remove(p)
            took = true
            if (accept) seat(p) else decline(p)
        }
        return outputs to took
    }

    @Deprecated("Does not check the code the host compared. Use acceptRequest(id, checkCode).")
    public fun acceptJoin(id: Int): List<RoomOutput> = step {
        takeRequest(id)?.let(::seat)
    }

    @Deprecated("Does not check the code the host compared. Use declineRequest(id, checkCode).")
    public fun declineJoin(id: Int): List<RoomOutput> = step {
        takeRequest(id)?.let(::decline)
    }

    private fun seat(p: Pending) {
        when {
            phase != Phase.LOBBY -> refuse(p.conn, RefuseReason.GAME_STARTED, GAME_STARTED)
            seats.size >= config.maxSeats -> refuse(p.conn, RefuseReason.ROOM_FULL, ROOM_FULL)
            else -> {
                seats += Seat(p.name, SeatKind.PLAYER, p.conn).apply { joinId = p.joinId }
                welcome(seats.lastIndex)
            }
        }
    }

    private fun decline(p: Pending) = refuse(p.conn, RefuseReason.DECLINED, "The host did not let you in.")

    public fun start(seed: Long): List<RoomOutput> = step {
        if (!canStart) return@step
        refuseAllRequests(RefuseReason.GAME_STARTED, GAME_STARTED)
        state = game.newGame(seats.size, seed)
        phase = Phase.PLAYING
        advance()
    }

    /** [seenSeq]: the seq of the view the host acted on (see [ClientMsg.Move.seenSeq]). */
    public fun hostMove(move: M, seenSeq: Int? = null): List<RoomOutput> = step { play(0, move, seenSeq) }

    /** The host closes the room: everyone is told and disconnected. */
    public fun hostLeave(): List<RoomOutput> = step {
        closeAll()
    }

    /** [hostLeave] without the due bot moves and deadlines first, so a game call that throws cannot keep the room open. */
    internal fun closeNow(): List<RoomOutput> {
        out = mutableListOf()
        if (phase != Phase.CLOSED) closeAll()
        return out
    }

    private fun closeAll() {
        phase = Phase.CLOSED
        (seats.drop(1).mapNotNull { it.conn } + pending.map { it.conn }).forEach {
            out += RoomOutput.Send(it, HostMsg.RoomClosed(CloseReason.HOST_LEFT))
            out += RoomOutput.Close(it)
        }
        pending.clear()
    }

    /**
     * One room call: the work already due, then [block]. All or nothing: when a game call in [block] throws, the room is
     * as it was before the call and the error goes to the caller. An error in the due work is not this caller's: that
     * work is undone and stays due, and the error goes to [afterDueWork].
     */
    private inline fun step(block: () -> Unit): List<RoomOutput> {
        out = mutableListOf()
        if (phase != Phase.CLOSED) {
            var failed = false
            undoOnError {
                undoOnError(::playDue)?.let { failed = true; afterDueWork(it) }
                block()
            }?.let { throw it }
            if (!failed) afterDueWork(null)
        }
        return out
    }

    private fun playDue() {
        expireDropped()
        fireDue()
    }

    /** Runs [work]. When it throws, puts back the room as it was before and returns the error; null when all went well. */
    private inline fun undoOnError(work: () -> Unit): Throwable? {
        val undo = undo()
        return try {
            work()
            null
        } catch (e: Throwable) {
            undo()
            e
        }
    }

    /** Keeps the whole room as it is now; the answer puts it back. */
    private fun undo(): () -> Unit {
        val seats0 = seats.map { it.copy() }
        val pending0 = pending.map { it.copy(shownCodes = it.shownCodes.toMutableSet()) }
        val (nextRequest0, pausedAt0) = nextRequest to pausedAt
        val (out0, outSize0) = out to out.size
        val (phase0, state0, plan0) = Triple(phase, state, plan)
        val (botAt0, turnSeat0, turnDeadline0) = Triple(botAt, turnSeat, turnDeadline)
        val (seq0, gameSeq0) = seq to gameSeq
        return {
            seats.clear(); seats += seats0
            pending.clear(); pending += pending0
            nextRequest = nextRequest0; pausedAt = pausedAt0
            out = out0; out.subList(outSize0, out.size).clear()
            phase = phase0; state = state0; plan = plan0
            botAt = botAt0; turnSeat = turnSeat0; turnDeadline = turnDeadline0
            seq = seq0; gameSeq = gameSeq0
        }
    }

    private fun hello(conn: String, h: ClientMsg.Hello) {
        val refusal = when {
            h.protocolVersion != PROTOCOL_VERSION -> RefuseReason.PROTOCOL_MISMATCH to
                "This room uses a different version of nearby play. Update the app on both phones."
            h.gameId != game.gameId -> RefuseReason.WRONG_GAME to "This room is for another game."
            h.gameVersion != config.gameVersion -> RefuseReason.GAME_VERSION_MISMATCH to
                "The host has game version ${config.gameVersion}, you have ${h.gameVersion}. Update the app on both phones."
            h.reconnectToken == null && h.roomSecret != null && !sameSecret(h.roomSecret, config.roomSecret) ->
                RefuseReason.WRONG_SECRET to "Wrong room code."
            else -> null
        }
        if (refusal != null) return refuse(conn, refusal.first, refusal.second)

        if (h.reconnectToken != null) {
            val seat = seats.indexOfFirst { t -> listOfNotNull(t.token, t.heldToken).any { sameSecret(it, h.reconnectToken) } }
            if (seat < 0) return refuse(conn, RefuseReason.RECONNECT_EXPIRED, "Your seat is gone. Join again.")
            seats[seat].joinId = null // a token means the Welcome arrived
            seats[seat].heldToken = h.reconnectToken
            return reseat(seat, conn)
        }
        if (h.joinId != null) {
            // A retry of a join whose first socket died before its Welcome: same seat, or same request, again.
            val seat = seats.indexOfFirst { t -> t.joinId?.let { sameSecret(it, h.joinId) } == true }
            if (seat >= 0) return reseat(seat, conn)
            pending.firstOrNull { p -> p.joinId?.let { sameSecret(it, h.joinId) } == true }?.let { p ->
                if (p.conn != conn) out += RoomOutput.Close(p.conn)
                p.conn = conn
                p.checkCode = checkCodeOf(conn)
                if (p.checkCode.isNotEmpty() && !p.shownCodes.add(p.checkCode)) {
                    // The new connection shows a code this request showed before (six digits: rare), so an answer the
                    // host meant for an earlier connection could reach it. Drop the request; a later try by the joiner,
                    // if it comes, is a new request with a new id.
                    pending.remove(p)
                    out += RoomOutput.Close(conn)
                    return
                }
                if (h.roomSecret != null) out += RoomOutput.Send(conn, HostMsg.Waiting)
                return
            }
        }
        if (phase != Phase.LOBBY) return refuse(conn, RefuseReason.GAME_STARTED, GAME_STARTED)
        if (seats.size >= config.maxSeats) return refuse(conn, RefuseReason.ROOM_FULL, ROOM_FULL)
        if (h.roomSecret == null || config.approveCodeJoins) { // the secret, if any, was checked above
            if (pending.size >= config.maxPendingRequests) {
                return refuse(conn, RefuseReason.TOO_MANY_REQUESTS, "The host has too many requests. Try again soon.")
            }
            pending += Pending(nextRequest++, conn, cleanName(h.name, seats.size), roomNow(), checkCodeOf(conn), h.joinId)
            if (h.roomSecret != null) out += RoomOutput.Send(conn, HostMsg.Waiting) // a code joiner expects a seat
            return
        }
        seats += Seat(cleanName(h.name, seats.size), SeatKind.PLAYER, conn).apply { joinId = h.joinId }
        welcome(seats.lastIndex)
    }

    /** The seat's player is back on [conn] (with their token, or their join id before any Welcome). */
    private fun reseat(seat: Int, conn: String) {
        // A bot seat that was not taken over after the reconnect window was left or kicked: nobody gets it back.
        if (seats[seat].kind == SeatKind.BOT && !seats[seat].takenOver) {
            return refuse(conn, RefuseReason.RECONNECT_EXPIRED, "Your seat is gone. Join again.")
        }
        seats[seat].conn?.takeIf { it != conn }?.let { out += RoomOutput.Close(it) } // a half-open old socket
        seats[seat].conn = conn
        seats[seat].droppedAt = null
        val returning = seats[seat].takenOver
        // Back after the window: the seat is theirs again at once and any bot plan made for it is dropped.
        if (returning) seats[seat].apply { kind = SeatKind.PLAYER; takenOver = false }
        welcome(seat)
        if (returning) {
            schedule()
            changed()
        } else if (phase != Phase.LOBBY) {
            sendView(seat)
        }
    }

    private fun takeRequest(id: Int) = pending.find { it.id == id }?.also { pending.remove(it) }

    private fun refuseAllRequests(reason: RefuseReason, message: String) {
        pending.forEach { refuse(it.conn, reason, message) }
        pending.clear()
    }

    private fun refuse(conn: String, reason: RefuseReason, message: String) {
        out += RoomOutput.Send(conn, HostMsg.Refused(reason, message))
        out += RoomOutput.Close(conn)
    }

    /** A fresh token on every welcome, so an old one stops working as soon as the joiner shows it got the new one. */
    private fun welcome(seat: Int) {
        val token = newToken()
        seats[seat].token = token
        out += RoomOutput.Send(seats[seat].conn!!, HostMsg.Welcome(token, lobbyFor(seat)))
        broadcastLobby(except = seat)
    }

    private fun remoteMove(seat: Int, msg: ClientMsg.Move) {
        val move = try {
            NearbyProtocol.json.decodeFromJsonElement(game.moveSerializer, msg.move)
        } catch (_: IllegalArgumentException) {
            return reject(seat, "Unknown move.")
        }
        play(seat, move, msg.seenSeq)
    }

    private fun play(seat: Int, move: M, seenSeq: Int? = null) {
        val current = state
        if (phase != Phase.PLAYING || current == null) return reject(seat, "No game is running.")
        game.apply(current, seat, move).fold(
            onSuccess = {
                state = it
                advance(mover = seat)
            },
            onFailure = {
                if (seenSeq != null && seenSeq < gameSeq) {
                    // Legal on the screen the player saw, but someone else moved first: say so and show the table now.
                    reject(seat, TOO_LATE)
                    sendView(seat)
                } else {
                    reject(seat, it.message ?: "That move is not allowed.")
                }
            },
        )
    }

    private fun reject(seat: Int, message: String) {
        seats[seat].conn?.let { out += RoomOutput.Send(it, HostMsg.MoveRejected(message)) }
    }

    /**
     * Lobby: the seat goes away. In a game: a bot plays it from now on; after a drop past the reconnect window
     * ([keepToken]) the player can still come back with their token and take it over again. After the game
     * ([Phase.OVER]): the seat keeps its kind and name, so the result still shows the player; only the connection goes.
     */
    private fun drop(seat: Int, keepToken: Boolean = false) {
        if (phase == Phase.LOBBY) {
            seats.removeAt(seat)
            broadcastLobby()
            return
        }
        if (phase == Phase.OVER) {
            seats[seat].apply { conn = null; droppedAt = null }
            broadcastLobby()
            return
        }
        seats[seat].apply {
            kind = SeatKind.BOT
            takenOver = keepToken
            if (!keepToken) {
                token = null
                heldToken = null
                joinId = null
            }
            conn = null
            droppedAt = null
            ready = true
        }
        advance()
    }

    private fun expireDropped() {
        if (isPaused) return // the host is away: requests and seat windows wait for resume()
        val now = clock()
        pending.filter { now - it.at >= config.requestTimeoutMs }.forEach {
            pending.remove(it)
            refuse(it.conn, RefuseReason.REQUEST_TIMED_OUT, "The host did not answer.")
        }
        for (i in seats.indices.reversed()) {
            val at = seats[i].droppedAt ?: continue
            if (now - at >= config.reconnectWindowMs) drop(i, keepToken = true)
        }
    }

    /**
     * After the game changed ([mover] made the move): bots now (no delay) or a planned bot move, the turn clock, then
     * everyone's view.
     */
    private fun advance(mover: Int? = null) {
        // The turn may leave the clock's seat and come back within these moves: that is a new turn, with a new clock.
        var turnLeft = turnAway()
        if (config.botDelayMs == 0L) runBots { if (!turnLeft) turnLeft = turnAway() }
        schedule(restartClockFor = mover, turnMoved = turnLeft)
        changed()
    }

    /** Only with a clock to keep, and never asks a finished game whose turn it is. */
    private fun turnAway() = turnSeat != null && state?.takeUnless(game::isOver)?.let { game.currentSeat(it, seats.size) } != turnSeat

    private fun botSeats() = seats.indices.filter { seats[it].kind == SeatKind.BOT }.toSet()

    /**
     * Plans what is due against the current state. Bots: one [NearbyGame.nextBotMove] answer, played after
     * [RoomConfig.botDelayMs] unless another move lands first (then this runs again and the plan is replaced). Clock:
     * the human whose turn it is keeps their deadline until the turn moves to another seat or they move themselves,
     * so an off-turn bot move (a catch) does not eat or reset their time.
     */
    private fun schedule(restartClockFor: Int? = null, turnMoved: Boolean = false) {
        plan = null
        botAt = null
        val s = state
        if (s == null || phase != Phase.PLAYING || game.isOver(s)) {
            turnSeat = null
            turnDeadline = null
            return
        }
        val bots = botSeats()
        if (bots.isNotEmpty() && config.botDelayMs > 0) {
            plan = game.nextBotMove(s, bots, seats.size)?.takeIf { it.seat in bots }
            if (plan != null) botAt = roomNow() + config.botDelayMs
        }
        val human = game.currentSeat(s, seats.size)?.takeIf { it in seats.indices && seats[it].kind != SeatKind.BOT }
        when {
            human == null || config.turnTimeoutMs <= 0 -> {
                turnSeat = null
                turnDeadline = null
            }
            // Not on a null deadline alone: a clock stopped for want of a move stays stopped until the turn moves on.
            human != turnSeat || turnMoved || restartClockFor == human -> {
                turnSeat = human
                turnDeadline = roomNow() + config.turnTimeoutMs
            }
        }
    }

    /**
     * Plays the one thing that is due, the earlier first (a tie goes to the turn clock): the bots' planned move, or the
     * bot move for a human whose time ran out. Either way the move counts as applied, so pending plans are replaced.
     */
    private fun fireDue() {
        if (isPaused) return // no turn runs out and no bot moves while the host is away
        val now = clock()
        val s = state ?: return
        if (phase != Phase.PLAYING) return
        val clockDue = turnDeadline?.takeIf { now >= it }
        val botDue = botAt?.takeIf { now >= it }
        val byClock = clockDue != null && (botDue == null || clockDue <= botDue)
        val (seat, move) = when {
            byClock -> turnSeat?.let { it to game.botMove(s, it) }
            botDue != null -> plan?.let { it.seat to it.move }
            else -> null
        } ?: return
        val next = move?.let { game.apply(s, seat, it).getOrNull() }
        if (next == null) { // the game offered nothing playable: stop that one rather than spin on it; the other stays
            trace("room: due move for seat $seat was not playable; stopping ${if (byClock) "the turn clock" else "the bot plan"}")
            if (byClock) {
                turnDeadline = null
                resendViews() // every screen drops the countdown that will not run out
            } else {
                plan = null
                botAt = null
            }
            return
        }
        state = next
        advance(mover = seat)
    }

    /** No delay: bots play until none wants to, at most [MAX_BOT_STEPS] moves; hitting the cap stops, never throws. */
    private fun runBots(afterEach: () -> Unit) {
        repeat(MAX_BOT_STEPS) {
            val s = state ?: return
            if (game.isOver(s)) return
            val bots = botSeats()
            val next = game.nextBotMove(s, bots, seats.size)?.takeIf { it.seat in bots } ?: return
            state = game.apply(s, next.seat, next.move).getOrNull()
                ?: return trace("room: bot move for seat ${next.seat} was refused by the game; bots stop")
            afterEach()
        }
        trace("room: bots made $MAX_BOT_STEPS moves in a row; stopped (a game bug or an endless bot loop)")
    }

    /** The game changed: every seat gets its own view, and the lobby when the game ended. */
    private fun changed() {
        val s = state ?: return
        seq++
        gameSeq = seq
        if (game.isOver(s)) phase = Phase.OVER
        seats.indices.forEach(::sendView)
        broadcastLobby()
    }

    private fun sendView(seat: Int) {
        val conn = seats[seat].conn ?: return
        val view = NearbyProtocol.json.encodeToJsonElement(game.viewSerializer, game.viewFor(state ?: return, seat))
        // None while paused, and none for a clock already run out (the next room call plays for that seat).
        val turn = turnDeadline?.takeUnless { isPaused }?.let { it - roomNow() }?.takeIf { it > 0 }?.let { TurnInfo(turnSeat!!, it) }
        out += RoomOutput.Send(conn, HostMsg.View(seq, view, turn))
    }

    private fun broadcastLobby(except: Int = -1) {
        seats.forEachIndexed { i, s ->
            if (i != except) s.conn?.let { out += RoomOutput.Send(it, HostMsg.LobbyUpdate(lobbyFor(i))) }
        }
    }

    private fun lobbyFor(seat: Int) = Lobby(
        roomName = config.roomName,
        gameId = game.gameId,
        maxSeats = config.maxSeats,
        phase = phase,
        // The host's own seat shows not connected while it is paused, so joiners can say the host is away.
        seats = seats.mapIndexed { i, it -> SeatInfo(it.name, it.kind, it.ready, (it.kind == SeatKind.BOT || it.conn != null) && !(i == 0 && isPaused)) },
        yourSeat = seat,
    )

    private fun seatOf(conn: String) = seats.indexOfFirst { it.conn == conn }.takeIf { it >= 0 }

    private companion object {
        const val MAX_NAME = 20
        const val GAME_STARTED = "The game has already started."
        const val ROOM_FULL = "The room is full."
        const val MAX_BOT_STEPS = 10_000
        const val TOO_LATE = "Too late, another player already did that."

        fun cleanName(raw: String, seat: Int) =
            raw.filter { !it.isISOControl() }.trim().cutText(MAX_NAME).ifBlank { "Player ${seat + 1}" }

        /** Compares in time that does not depend on where the strings differ. */
        fun sameSecret(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            var diff = 0
            for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
            return diff == 0
        }
    }
}

/** A random 128-bit token from the platform's secure random source. */
internal fun secureToken(): String = secureRandomBytes(16).toHex()

internal expect fun secureRandomBytes(size: Int): ByteArray

internal const val SEED_BYTES = 8

/** The bytes as one big-endian Long (8 bytes fill it): a deal seed from [secureRandomBytes]. */
internal fun ByteArray.toSeed(): Long = fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }

internal fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
