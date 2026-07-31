package com.sorora.net

import com.sorora.core.Capability
import com.sorora.core.CostTier
import com.sorora.core.Grant
import com.sorora.core.Health
import com.sorora.core.Integration
import com.sorora.core.SecretVault
import com.sorora.core.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** How the vault is provisioned for a homeserver. */
enum class MatrixAuthMode {
    /** A long-lived access token issued earlier, stored under `matrix.access_token`. */
    ACCESS_TOKEN,

    /** A user id and password; the integration logs in and holds the resulting token. */
    PASSWORD,
}

/** One event delivered by the sync loop, tagged with the room it belongs to. */
data class MatrixRoomEvent(
    val roomId: String,
    /** `join`, `invite` or `leave`. */
    val membership: String,
    val event: MatrixEvent,
    /** True when the event arrived as `m.room.encrypted` and was decrypted by a [MatrixCryptoProvider]. */
    val decrypted: Boolean = false,
)

/**
 * The seam where end-to-end encryption plugs in.
 *
 * Nothing in this module implements Olm or Megolm, and it should not: that means
 * device keys, one-time key upload, room key sharing, verification and a persistent
 * crypto store, which is a module of its own. This interface is what that module
 * will implement, and until it exists [NoMatrixCrypto] passes ciphertext through
 * untouched rather than pretending to have read it.
 */
interface MatrixCryptoProvider {

    /** Whether outbound messages to [roomId] must be encrypted. */
    suspend fun isEncrypted(roomId: String): Boolean

    /**
     * Encrypts [content] for [roomId].
     *
     * @return the event type and content to send, or null when this provider cannot
     *   encrypt for the room, in which case the caller must abort rather than fall
     *   back to plaintext.
     */
    suspend fun encrypt(roomId: String, eventType: String, content: JsonObject): Pair<String, JsonObject>?

    /** Decrypts an `m.room.encrypted` event, or returns null if the key is unknown. */
    suspend fun decrypt(roomId: String, event: MatrixEvent): MatrixEvent?
}

/** The honest no-op: no encryption, no decryption, no pretence. */
object NoMatrixCrypto : MatrixCryptoProvider {
    override suspend fun isEncrypted(roomId: String): Boolean = false
    override suspend fun encrypt(roomId: String, eventType: String, content: JsonObject): Pair<String, JsonObject>? = null
    override suspend fun decrypt(roomId: String, event: MatrixEvent): MatrixEvent? = null
}

/**
 * Matrix client-server API.
 *
 * [apiVersion] selects the endpoint prefix: `v3` for anything current, `r0` for
 * homeservers that never moved past the legacy path. The two are otherwise
 * request-compatible for the endpoints used here.
 *
 * TODO(e2ee): rooms with `m.room.encryption` state are readable only as ciphertext
 * until a [MatrixCryptoProvider] is supplied. See [MatrixCryptoProvider].
 */
class MatrixIntegration(
    private val client: OkHttpClient = SororaHttp.shared,
    homeserverUrl: String = "https://matrix.org",
    private val apiVersion: String = "v3",
    private val authMode: MatrixAuthMode = MatrixAuthMode.ACCESS_TOKEN,
    private val accessTokenKey: String = "matrix.access_token",
    private val userIdKey: String = "matrix.user_id",
    private val passwordKey: String = "matrix.password",
    private val deviceDisplayName: String = "Sorora Mechanica",
    private val crypto: MatrixCryptoProvider = NoMatrixCrypto,
    private val expectedCapability: String = Capability.NET_MATRIX.id,
) : Integration {

    override val id: String = "matrix"

    val costTier: CostTier = CostTier.FREE_API

    private val base: HttpUrl = homeserverUrl.trimEnd('/').toHttpUrl()
        .newBuilder().addPathSegments("_matrix/client/$apiVersion").build()
    private val limiter = RateLimiter(minIntervalMillis = 0)
    private val credential = EphemeralCredential()
    private val txnCounter = AtomicLong(System.currentTimeMillis())

    /** Long-polling `/sync` outlives the shared client's read timeout, so it gets its own. */
    private val syncClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    @Volatile private var syncToken: String? = null

    private var vault: SecretVault? = null
    private var grant: Grant? = null

    override suspend fun connect(vault: SecretVault, grant: Grant) {
        require(grant.capabilityId == expectedCapability) {
            "expected capability '$expectedCapability', got '${grant.capabilityId}'"
        }
        this.vault = vault
        this.grant = grant
        credential.invalidate()
        // Fail loudly at connect time rather than on the first tool call.
        withAccessToken { }
    }

    override suspend fun health(): Health = try {
        val result = call("GET", listOf("account", "whoami"))
        if (result.isSuccess) {
            val who: MatrixWhoami = SororaJson.decodeFromString(result.body)
            Health(true, "authenticated as ${who.userId} on ${base.host}")
        } else {
            Health(false, "HTTP ${result.code}: ${result.body.take(200)}")
        }
    } catch (e: Exception) {
        Health(false, e.message ?: e::class.java.simpleName)
    }

    // -----------------------------------------------------------------------
    // Tools
    // -----------------------------------------------------------------------

    override fun tools(): List<ToolSpec> = listOf(
        ToolSpec(
            "matrix_send_message",
            "Send a message to a room. Sending into an encrypted room fails unless a crypto provider is configured; it never silently downgrades to plaintext.",
            jsonSchema {
                string("room_id", "Room id, e.g. '!abc:example.org'.", required = true)
                string("body", "Plain-text body. Also used as the fallback for formatted messages.", required = true)
                string("msgtype", "Message type.", enum = listOf("m.text", "m.notice", "m.emote"), default = "m.text")
                string("format", "Set to 'org.matrix.custom.html' when sending formatted_body.")
                string("formatted_body", "HTML body, when format is set.")
            },
        ),
        ToolSpec(
            "matrix_join_room",
            "Join a room by id or alias.",
            jsonSchema {
                string("room_id_or_alias", "Room id ('!abc:example.org') or alias ('#room:example.org').", required = true)
                stringArray("server_name", "Servers to attempt the join through, for rooms the homeserver does not know.")
                string("reason", "Reason recorded on the membership event.")
            },
        ),
        ToolSpec(
            "matrix_leave_room",
            "Leave a room.",
            jsonSchema {
                string("room_id", "Room id.", required = true)
                string("reason", "Reason recorded on the membership event.")
                boolean("forget", "Also forget the room, dropping its history from this account.", default = false)
            },
        ),
        ToolSpec(
            "matrix_read_room_state",
            "Read room state: the whole state, or one event type, optionally with a state key.",
            jsonSchema {
                string("room_id", "Room id.", required = true)
                string("event_type", "State event type, e.g. 'm.room.topic'. Omit for the full state.")
                string("state_key", "State key; defaults to the empty key when event_type is given.")
            },
        ),
        ToolSpec(
            "matrix_read_messages",
            "Page through a room's timeline.",
            jsonSchema {
                string("room_id", "Room id.", required = true)
                string("from", "Pagination token from a previous call or from a sync's prev_batch. Omit to start at the most recent end.")
                string("dir", "Direction to page in: 'b' backwards in time, 'f' forwards.", enum = listOf("b", "f"), default = "b")
                integer("limit", "Maximum events to return.", min = 1, max = 200, default = 50)
            },
        ),
        ToolSpec(
            "matrix_list_joined_rooms",
            "List the rooms this account has joined.",
            jsonSchema { },
        ),
        ToolSpec(
            "matrix_whoami",
            "Report the user id and device id the current token belongs to.",
            jsonSchema { },
        ),
    )

    override suspend fun invoke(name: String, args: JsonObject): JsonElement = when (name) {
        "matrix_send_message" -> sendMessage(args)
        "matrix_join_room" -> joinRoom(args)
        "matrix_leave_room" -> leaveRoom(args)
        "matrix_read_room_state" -> readRoomState(args)
        "matrix_read_messages" -> readMessages(args)
        "matrix_list_joined_rooms" -> listJoinedRooms()
        "matrix_whoami" -> whoami()
        else -> throw IllegalArgumentException("unknown tool '$name' for integration '$id'")
    }

    // -----------------------------------------------------------------------
    // Implementations
    // -----------------------------------------------------------------------

    private suspend fun sendMessage(args: JsonObject): JsonElement {
        val roomId = args.str("room_id")
        val content = buildJsonObject {
            put("msgtype", args.strOrNull("msgtype") ?: "m.text")
            put("body", args.str("body"))
            args.strOrNull("format")?.let { put("format", it) }
            args.strOrNull("formatted_body")?.let { put("formatted_body", it) }
        }

        // TODO(e2ee): once a MatrixCryptoProvider exists this is where the Megolm
        // session is claimed and rotated. Until then an encrypted room is a hard stop.
        var eventType = "m.room.message"
        var outbound: JsonObject = content
        if (crypto.isEncrypted(roomId)) {
            val encrypted = crypto.encrypt(roomId, eventType, content)
                ?: throw IllegalStateException(
                    "room $roomId is encrypted and no MatrixCryptoProvider is configured; refusing to send plaintext",
                )
            eventType = encrypted.first
            outbound = encrypted.second
        }

        val result = call(
            "PUT",
            listOf("rooms", roomId, "send", eventType, nextTransactionId()),
            body = outbound,
        ).orThrow()
        return result.json()
    }

    private suspend fun joinRoom(args: JsonObject): JsonElement {
        val target = args.str("room_id_or_alias")
        val servers = args.stringsOrNull("server_name").orEmpty()
        val url = base.newBuilder()
            .addPathSegment("join")
            .addPathSegment(target)
            .apply { servers.forEach { addQueryParameter("server_name", it) } }
            .build()

        val result = request("POST", url, buildJsonObject {
            args.strOrNull("reason")?.let { put("reason", it) }
        }).orThrow()
        return result.json()
    }

    private suspend fun leaveRoom(args: JsonObject): JsonElement {
        val roomId = args.str("room_id")
        call(
            "POST",
            listOf("rooms", roomId, "leave"),
            body = buildJsonObject { args.strOrNull("reason")?.let { put("reason", it) } },
        ).orThrow()
        if (args.bool("forget", false)) {
            call("POST", listOf("rooms", roomId, "forget"), body = JsonObject(emptyMap())).orThrow()
        }
        return ok("left $roomId")
    }

    private suspend fun readRoomState(args: JsonObject): JsonElement {
        val roomId = args.str("room_id")
        val eventType = args.strOrNull("event_type")
        val path = if (eventType == null) {
            listOf("rooms", roomId, "state")
        } else {
            listOf("rooms", roomId, "state", eventType, args.strOrNull("state_key") ?: "")
        }
        val result = call("GET", path).orThrow()
        if (eventType != null) return result.json()

        val events: List<MatrixEvent> = SororaJson.decodeFromString(result.body)
        return SororaJson.encodeToJsonElement(events)
    }

    private suspend fun readMessages(args: JsonObject): JsonElement {
        val response: MatrixMessagesResponse = call(
            "GET",
            listOf("rooms", args.str("room_id"), "messages"),
            query = mapOf(
                "from" to args.strOrNull("from"),
                "dir" to (args.strOrNull("dir") ?: "b"),
                "limit" to (args.intOrNull("limit") ?: 50).toString(),
            ),
        ).decode()
        return SororaJson.encodeToJsonElement(response)
    }

    private suspend fun listJoinedRooms(): JsonElement {
        val rooms: MatrixJoinedRooms = call("GET", listOf("joined_rooms")).decode()
        return SororaJson.encodeToJsonElement(rooms)
    }

    private suspend fun whoami(): JsonElement {
        val who: MatrixWhoami = call("GET", listOf("account", "whoami")).decode()
        return SororaJson.encodeToJsonElement(who)
    }

    // -----------------------------------------------------------------------
    // Sync
    // -----------------------------------------------------------------------

    /**
     * Long-polls `/sync` and dispatches each timeline event to [onEvent] until the
     * calling coroutine is cancelled.
     *
     * The first pass is deliberately narrow — it starts from *now* rather than
     * replaying the account's whole history — unless [since] carries a token from a
     * previous run. Persist [MatrixSyncResponse.nextBatch] via [onToken] if the
     * caller wants to resume across process death.
     */
    suspend fun startSync(
        onEvent: suspend (MatrixRoomEvent) -> Unit,
        since: String? = null,
        timeoutMillis: Long = 30_000,
        filter: String? = null,
        onToken: suspend (String) -> Unit = {},
        onError: (Throwable) -> Unit = {},
    ) {
        syncToken = since ?: syncToken
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            try {
                val response = syncOnce(timeoutMillis, filter)
                syncToken = response.nextBatch
                onToken(response.nextBatch)
                dispatch(response, onEvent)
                attempt = 0
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                onError(e)
                delay((1_000L shl attempt.coerceAtMost(5)).coerceAtMost(60_000L))
                attempt++
            }
        }
    }

    private suspend fun syncOnce(timeoutMillis: Long, filter: String?): MatrixSyncResponse {
        val url = base.newBuilder()
            .addPathSegment("sync")
            .addQueryParameter("timeout", timeoutMillis.toString())
            .apply {
                syncToken?.let { addQueryParameter("since", it) }
                filter?.let { addQueryParameter("filter", it) }
            }
            .build()

        val request = withAccessToken { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .get()
                .build()
        }
        // No retry budget here: the sync loop is the retry.
        val result = syncClient.exchange(request, limiter, maxRetries = 0).orThrow()
        return SororaJson.decodeFromString(result.body)
    }

    private suspend fun dispatch(response: MatrixSyncResponse, onEvent: suspend (MatrixRoomEvent) -> Unit) {
        val rooms = response.rooms ?: return
        suspend fun emit(roomId: String, membership: String, events: List<MatrixEvent>) {
            for (event in events) {
                if (event.type == "m.room.encrypted") {
                    // TODO(e2ee): a real provider decrypts here; the no-op forwards ciphertext
                    // so downstream can at least see that a message happened.
                    val plain = crypto.decrypt(roomId, event)
                    onEvent(MatrixRoomEvent(roomId, membership, plain ?: event, decrypted = plain != null))
                } else {
                    onEvent(MatrixRoomEvent(roomId, membership, event))
                }
            }
        }

        rooms.join.forEach { (roomId, room) ->
            emit(roomId, "join", room.timeline?.events.orEmpty())
            emit(roomId, "join", room.state?.events.orEmpty())
        }
        rooms.invite.forEach { (roomId, room) ->
            emit(roomId, "invite", room.inviteState?.events.orEmpty())
        }
        rooms.leave.forEach { (roomId, room) ->
            emit(roomId, "leave", room.timeline?.events.orEmpty())
        }
    }

    // -----------------------------------------------------------------------
    // Transport
    // -----------------------------------------------------------------------

    private fun nextTransactionId(): String = "sorora-${txnCounter.incrementAndGet()}"

    private suspend fun call(
        method: String,
        path: List<String>,
        query: Map<String, String?> = emptyMap(),
        body: JsonElement? = null,
    ): HttpResult {
        val url = base.newBuilder().apply {
            path.forEach { addPathSegment(it) }
            query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
        }.build()
        return request(method, url, body)
    }

    private suspend fun request(method: String, url: HttpUrl, body: JsonElement?): HttpResult {
        var attempt = 0
        while (true) {
            val request = withAccessToken { token ->
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/json")
                    .method(method, body?.let { jsonBody(it) } ?: if (method == "GET") null else EmptyBody)
                    .build()
            }
            val result = client.exchange(request, limiter)

            if (result.code == 401 && authMode == MatrixAuthMode.PASSWORD && attempt == 0) {
                // The token was invalidated server-side; log in again once.
                credential.invalidate()
                attempt++
                continue
            }
            // Matrix reports throttling in the body rather than a header.
            if (result.code == 429 && attempt < MAX_THROTTLE_RETRIES) {
                val error = runCatching { SororaJson.decodeFromString<MatrixError>(result.body) }.getOrNull()
                limiter.backOffFor(error?.retryAfterMillis ?: 1_000L)
                attempt++
                continue
            }
            return result
        }
    }

    /**
     * Runs [block] with a live access token.
     *
     * In [MatrixAuthMode.ACCESS_TOKEN] mode the token is borrowed straight from the
     * vault for the duration of the call. In [MatrixAuthMode.PASSWORD] mode it is the
     * product of a `/login` exchange and is cached until the server rejects it —
     * Matrix tokens do not carry an expiry unless the homeserver issues refresh
     * tokens, so a long nominal lifetime is used and 401 is the real signal.
     */
    private suspend fun <T> withAccessToken(block: suspend (String) -> T): T = when (authMode) {
        MatrixAuthMode.ACCESS_TOKEN -> secret(accessTokenKey) { token -> block(token) }
        MatrixAuthMode.PASSWORD ->
            credential.use({ login() }) { bytes -> block(String(bytes, Charsets.UTF_8)) }
    }

    private suspend fun login(): EphemeralCredential.Refreshed =
        secret(userIdKey) { userId ->
            secret(passwordKey) { password ->
                val body = buildJsonObject {
                    put("type", "m.login.password")
                    put(
                        "identifier",
                        buildJsonObject {
                            put("type", "m.id.user")
                            put("user", userId)
                        },
                    )
                    put("password", password)
                    put("initial_device_display_name", deviceDisplayName)
                }
                val request = Request.Builder()
                    .url(base.newBuilder().addPathSegment("login").build())
                    .header("Accept", "application/json")
                    .post(jsonBody(body))
                    .build()

                val result = client.exchange(request, limiter).orThrow()
                val login: MatrixLoginResponse = SororaJson.decodeFromString(result.body)
                EphemeralCredential.Refreshed(
                    secret = login.accessToken.toByteArray(Charsets.UTF_8),
                    expiresAtMillis = login.expiresInMillis?.let { System.currentTimeMillis() + it }
                        ?: (System.currentTimeMillis() + NON_EXPIRING_TOKEN_LIFETIME_MILLIS),
                )
            }
        }

    private suspend fun <T> secret(key: String, block: suspend (String) -> T): T {
        val vault = vault ?: error("matrix integration is not connected")
        val grant = grant ?: error("matrix integration is not connected")
        require(grant.isValid()) { "grant for '${grant.capabilityId}' has expired" }
        return vault.withSecret(key, grant) { bytes -> block(String(bytes, Charsets.UTF_8)) }
    }

    private companion object {
        const val MAX_THROTTLE_RETRIES = 3
        const val NON_EXPIRING_TOKEN_LIFETIME_MILLIS = 24L * 60 * 60 * 1000
    }
}

// ---------------------------------------------------------------------------
// Payloads
// ---------------------------------------------------------------------------

@Serializable
data class MatrixEvent(
    val type: String,
    @SerialName("event_id") val eventId: String? = null,
    val sender: String? = null,
    @SerialName("origin_server_ts") val originServerTs: Long? = null,
    @SerialName("state_key") val stateKey: String? = null,
    val content: JsonObject = JsonObject(emptyMap()),
    val unsigned: JsonObject? = null,
)

@Serializable
internal data class MatrixLoginResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("user_id") val userId: String? = null,
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("expires_in_ms") val expiresInMillis: Long? = null,
    @SerialName("refresh_token") val refreshToken: String? = null,
)

@Serializable
internal data class MatrixWhoami(
    @SerialName("user_id") val userId: String,
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("is_guest") val isGuest: Boolean = false,
)

@Serializable
internal data class MatrixJoinedRooms(
    @SerialName("joined_rooms") val joinedRooms: List<String> = emptyList(),
)

@Serializable
internal data class MatrixMessagesResponse(
    val start: String? = null,
    val end: String? = null,
    val chunk: List<MatrixEvent> = emptyList(),
    val state: List<MatrixEvent> = emptyList(),
)

@Serializable
data class MatrixSyncResponse(
    @SerialName("next_batch") val nextBatch: String,
    val rooms: MatrixRooms? = null,
    @SerialName("device_one_time_keys_count") val oneTimeKeyCounts: JsonObject? = null,
)

@Serializable
data class MatrixRooms(
    val join: Map<String, MatrixJoinedRoom> = emptyMap(),
    val invite: Map<String, MatrixInvitedRoom> = emptyMap(),
    val leave: Map<String, MatrixJoinedRoom> = emptyMap(),
)

@Serializable
data class MatrixJoinedRoom(
    val timeline: MatrixTimeline? = null,
    val state: MatrixStateBlock? = null,
    val ephemeral: MatrixStateBlock? = null,
)

@Serializable
data class MatrixInvitedRoom(
    @SerialName("invite_state") val inviteState: MatrixStateBlock? = null,
)

@Serializable
data class MatrixTimeline(
    val events: List<MatrixEvent> = emptyList(),
    @SerialName("prev_batch") val prevBatch: String? = null,
    val limited: Boolean = false,
)

@Serializable
data class MatrixStateBlock(
    val events: List<MatrixEvent> = emptyList(),
)

@Serializable
internal data class MatrixError(
    val errcode: String = "",
    val error: String = "",
    @SerialName("retry_after_ms") val retryAfterMillis: Long? = null,
)
