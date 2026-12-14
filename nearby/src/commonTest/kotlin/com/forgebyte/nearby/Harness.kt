package com.forgebyte.nearby

import kotlinx.serialization.json.JsonElement

/** A room with a fake clock and predictable tokens, plus helpers to read what it sent. */
class Harness<S, M, V>(
    game: NearbyGame<S, M, V>,
    val config: RoomConfig = config(),
    /** Each connection's check code; by default "code-<conn>", so a retry on a new connection gets a new code. */
    checkCodeOf: (conn: String) -> String = { "code-$it" },
    /** The room's clock; by default [now]. */
    clock: (() -> Long)? = null,
) {
    var now = 0L
    private var tokens = 0
    val room = Room(game, config, clock = clock ?: { now }, newToken = { "tok${++tokens}" }, checkCodeOf = checkCodeOf)

    /** Accepts request [id] with the check code it shows now, as a host that just compared it. */
    fun accept(id: Int) = room.acceptRequest(id, codeOf(id))

    /** Declines request [id] with the check code it shows now. */
    fun decline(id: Int) = room.declineRequest(id, codeOf(id))

    /** The code request [id] shows; one that is not there gets a code no request has, so the answer does nothing. */
    private fun codeOf(id: Int) = room.joinRequests.find { it.id == id }?.checkCode ?: "no such request"

    fun hello(
        conn: String,
        name: String = conn,
        token: String? = null,
        protocol: Int = PROTOCOL_VERSION,
        gameId: String = "fake",
        gameVersion: Int = GAME_VERSION,
        secret: String? = SECRET,
        joinId: String? = null,
    ) = room.onMessage(conn, ClientMsg.Hello(protocol, gameId, gameVersion, name, secret, token, joinId))

    /** A join request: a hello without the room code. */
    fun request(conn: String, name: String = conn, gameVersion: Int = GAME_VERSION, joinId: String? = null) =
        hello(conn, name, secret = null, gameVersion = gameVersion, joinId = joinId)

    companion object {
        const val GAME_VERSION = 7
        const val SECRET = "s3cret"
        const val WINDOW = 30_000L

        const val REQUEST_TIMEOUT = 20_000L

        /** Pacing and the turn timer are off unless a test asks, so older tests keep their meaning. */
        fun config(maxSeats: Int = 4, minSeats: Int = 2, maxPending: Int = 4, botDelayMs: Long = 0, turnTimeoutMs: Long = 0,
                   approveCodeJoins: Boolean = false, requestTimeoutMs: Long = REQUEST_TIMEOUT) = RoomConfig(
            roomName = "Den",
            hostName = "Host",
            gameVersion = GAME_VERSION,
            roomSecret = SECRET,
            maxSeats = maxSeats,
            minSeats = minSeats,
            reconnectWindowMs = WINDOW,
            requestTimeoutMs = requestTimeoutMs,
            maxPendingRequests = maxPending,
            botDelayMs = botDelayMs,
            turnTimeoutMs = turnTimeoutMs,
            approveCodeJoins = approveCodeJoins,
        )
    }
}

fun List<RoomOutput>.to(conn: String): List<HostMsg> =
    filterIsInstance<RoomOutput.Send>().filter { it.conn == conn }.map { it.msg }

fun List<RoomOutput>.closed(conn: String) = RoomOutput.Close(conn) in this

fun List<RoomOutput>.welcome(conn: String) = to(conn).filterIsInstance<HostMsg.Welcome>().single()

fun List<RoomOutput>.lastLobby(conn: String): Lobby =
    to(conn).mapNotNull { (it as? HostMsg.LobbyUpdate)?.lobby ?: (it as? HostMsg.Welcome)?.lobby }.last()

fun List<RoomOutput>.views(conn: String): List<FakeView> = to(conn).filterIsInstance<HostMsg.View>()
    .map { NearbyProtocol.json.decodeFromJsonElement(FakeView.serializer(), it.view) }

fun move(card: String): ClientMsg.Move =
    ClientMsg.Move(NearbyProtocol.json.encodeToJsonElement(FakeMove.serializer(), FakeMove(card)))

fun jsonMove(element: JsonElement) = ClientMsg.Move(element)
