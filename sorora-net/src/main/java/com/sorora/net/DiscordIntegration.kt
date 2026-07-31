package com.sorora.net

import com.sorora.core.Capability
import com.sorora.core.CostTier
import com.sorora.core.Grant
import com.sorora.core.Health
import com.sorora.core.Integration
import com.sorora.core.SecretVault
import com.sorora.core.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** A dispatched gateway event. [data] is the raw `d` payload for the event type. */
data class DiscordGatewayEvent(
    val type: String,
    val sequence: Int?,
    val data: JsonElement,
)

/**
 * Discord bot REST (v10) plus a gateway client.
 *
 * The REST surface is the tool vocabulary; the gateway is a long-lived listener
 * started separately via [startGateway] so that a session can exist without the app
 * holding a socket open.
 */
class DiscordIntegration(
    private val client: OkHttpClient = SororaHttp.shared,
    apiBaseUrl: String = "https://discord.com/api/v10",
    private val tokenKey: String = "discord.bot_token",
    private val userAgent: String = "DiscordBot (https://github.com/gravermistakes/sorora-mechanica, 1.0)",
    private val expectedCapability: String = Capability.NET_DISCORD.id,
) : Integration {

    override val id: String = "discord"

    val costTier: CostTier = CostTier.FREE_API

    internal val base: HttpUrl = apiBaseUrl.trimEnd('/').toHttpUrl()
    private val limiters = RateLimiterRegistry(minIntervalMillis = 0, globalMinIntervalMillis = 20)

    private var vault: SecretVault? = null
    private var grant: Grant? = null

    override suspend fun connect(vault: SecretVault, grant: Grant) {
        require(grant.capabilityId == expectedCapability) {
            "expected capability '$expectedCapability', got '${grant.capabilityId}'"
        }
        this.vault = vault
        this.grant = grant
    }

    override suspend fun health(): Health = try {
        val result = call("GET", listOf("users", "@me"), bucket = "GET /users/@me")
        if (result.isSuccess) {
            val user: DiscordUser = SororaJson.decodeFromString(result.body)
            Health(true, "authenticated as ${user.username} (${user.id})")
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
            "discord_send_message",
            "Post a message to a channel. Mentions are suppressed unless allowed_mentions explicitly enables them.",
            jsonSchema {
                string("channel_id", "Target channel snowflake.", required = true)
                string("content", "Message body, up to 2000 characters.", required = true)
                string("reply_to_message_id", "Snowflake of a message in the same channel to reply to.")
                boolean("tts", "Send as text-to-speech.", default = false)
                obj("allowed_mentions", "Discord allowed_mentions object. Defaults to {\"parse\":[]}, which pings nobody.")
            },
        ),
        ToolSpec(
            "discord_read_channel_history",
            "Read recent messages in a channel, newest first.",
            jsonSchema {
                string("channel_id", "Channel snowflake.", required = true)
                integer("limit", "How many messages to return.", min = 1, max = 100, default = 50)
                string("before", "Return messages before this message snowflake.")
                string("after", "Return messages after this message snowflake.")
                string("around", "Return messages around this message snowflake.")
            },
        ),
        ToolSpec(
            "discord_list_guilds",
            "List the guilds this bot is a member of.",
            jsonSchema {
                integer("limit", "Maximum guilds to return.", min = 1, max = 200, default = 100)
                string("after", "Return guilds after this guild snowflake, for pagination.")
            },
        ),
        ToolSpec(
            "discord_list_channels",
            "List the channels of a guild.",
            jsonSchema {
                string("guild_id", "Guild snowflake.", required = true)
            },
        ),
        ToolSpec(
            "discord_list_roles",
            "List the roles defined in a guild.",
            jsonSchema {
                string("guild_id", "Guild snowflake.", required = true)
            },
        ),
        ToolSpec(
            "discord_create_role",
            "Create a role in a guild.",
            jsonSchema {
                string("guild_id", "Guild snowflake.", required = true)
                string("name", "Role name.", required = true)
                string("permissions", "Permission bitfield as a decimal string, e.g. '2048'.")
                integer("color", "RGB colour as an integer; 0 means no colour.")
                boolean("hoist", "Show members with this role separately in the sidebar.", default = false)
                boolean("mentionable", "Allow anyone to @mention this role.", default = false)
                string("reason", "Audit-log reason.")
            },
        ),
        ToolSpec(
            "discord_delete_role",
            "Delete a role from a guild.",
            jsonSchema {
                string("guild_id", "Guild snowflake.", required = true)
                string("role_id", "Role snowflake.", required = true)
                string("reason", "Audit-log reason.")
            },
        ),
        ToolSpec(
            "discord_add_member_role",
            "Grant a role to a guild member.",
            jsonSchema {
                string("guild_id", "Guild snowflake.", required = true)
                string("user_id", "Member's user snowflake.", required = true)
                string("role_id", "Role snowflake.", required = true)
                string("reason", "Audit-log reason.")
            },
        ),
        ToolSpec(
            "discord_remove_member_role",
            "Revoke a role from a guild member.",
            jsonSchema {
                string("guild_id", "Guild snowflake.", required = true)
                string("user_id", "Member's user snowflake.", required = true)
                string("role_id", "Role snowflake.", required = true)
                string("reason", "Audit-log reason.")
            },
        ),
    )

    override suspend fun invoke(name: String, args: JsonObject): JsonElement = when (name) {
        "discord_send_message" -> sendMessage(args)
        "discord_read_channel_history" -> readHistory(args)
        "discord_list_guilds" -> listGuilds(args)
        "discord_list_channels" -> listChannels(args)
        "discord_list_roles" -> listRoles(args)
        "discord_create_role" -> createRole(args)
        "discord_delete_role" -> deleteRole(args)
        "discord_add_member_role" -> setMemberRole(args, add = true)
        "discord_remove_member_role" -> setMemberRole(args, add = false)
        else -> throw IllegalArgumentException("unknown tool '$name' for integration '$id'")
    }

    // -----------------------------------------------------------------------
    // Implementations
    // -----------------------------------------------------------------------

    private suspend fun sendMessage(args: JsonObject): JsonElement {
        val channelId = args.str("channel_id")
        val body = buildJsonObject {
            put("content", args.str("content"))
            put("tts", args.bool("tts", false))
            put(
                "allowed_mentions",
                args.objOrNull("allowed_mentions") ?: buildJsonObject { put("parse", buildJsonArray { }) },
            )
            args.strOrNull("reply_to_message_id")?.let { messageId ->
                put(
                    "message_reference",
                    buildJsonObject {
                        put("message_id", messageId)
                        put("channel_id", channelId)
                        put("fail_if_not_exists", false)
                    },
                )
            }
        }
        val message: DiscordMessage = call(
            "POST",
            listOf("channels", channelId, "messages"),
            body = body,
            bucket = "POST /channels/$channelId/messages",
        ).decode()
        return SororaJson.encodeToJsonElement(message)
    }

    private suspend fun readHistory(args: JsonObject): JsonElement {
        val channelId = args.str("channel_id")
        val messages: List<DiscordMessage> = call(
            "GET",
            listOf("channels", channelId, "messages"),
            query = mapOf(
                "limit" to (args.intOrNull("limit") ?: 50).toString(),
                "before" to args.strOrNull("before"),
                "after" to args.strOrNull("after"),
                "around" to args.strOrNull("around"),
            ),
            bucket = "GET /channels/$channelId/messages",
        ).decode()
        return SororaJson.encodeToJsonElement(messages)
    }

    private suspend fun listGuilds(args: JsonObject): JsonElement {
        val guilds: List<DiscordGuild> = call(
            "GET",
            listOf("users", "@me", "guilds"),
            query = mapOf(
                "limit" to (args.intOrNull("limit") ?: 100).toString(),
                "after" to args.strOrNull("after"),
            ),
            bucket = "GET /users/@me/guilds",
        ).decode()
        return SororaJson.encodeToJsonElement(guilds)
    }

    private suspend fun listChannels(args: JsonObject): JsonElement {
        val guildId = args.str("guild_id")
        val channels: List<DiscordChannel> = call(
            "GET",
            listOf("guilds", guildId, "channels"),
            bucket = "GET /guilds/$guildId/channels",
        ).decode()
        return SororaJson.encodeToJsonElement(channels)
    }

    private suspend fun listRoles(args: JsonObject): JsonElement {
        val guildId = args.str("guild_id")
        val roles: List<DiscordRole> = call(
            "GET",
            listOf("guilds", guildId, "roles"),
            bucket = "GET /guilds/$guildId/roles",
        ).decode()
        return SororaJson.encodeToJsonElement(roles)
    }

    private suspend fun createRole(args: JsonObject): JsonElement {
        val guildId = args.str("guild_id")
        val role: DiscordRole = call(
            "POST",
            listOf("guilds", guildId, "roles"),
            body = buildJsonObject {
                put("name", args.str("name"))
                args.strOrNull("permissions")?.let { put("permissions", it) }
                args.intOrNull("color")?.let { put("color", it) }
                put("hoist", args.bool("hoist", false))
                put("mentionable", args.bool("mentionable", false))
            },
            reason = args.strOrNull("reason"),
            bucket = "POST /guilds/$guildId/roles",
        ).decode()
        return SororaJson.encodeToJsonElement(role)
    }

    private suspend fun deleteRole(args: JsonObject): JsonElement {
        val guildId = args.str("guild_id")
        call(
            "DELETE",
            listOf("guilds", guildId, "roles", args.str("role_id")),
            reason = args.strOrNull("reason"),
            bucket = "DELETE /guilds/$guildId/roles/{role}",
        ).orThrow()
        return ok("role ${args.str("role_id")} deleted")
    }

    private suspend fun setMemberRole(args: JsonObject, add: Boolean): JsonElement {
        val guildId = args.str("guild_id")
        val userId = args.str("user_id")
        val roleId = args.str("role_id")
        call(
            if (add) "PUT" else "DELETE",
            listOf("guilds", guildId, "members", userId, "roles", roleId),
            reason = args.strOrNull("reason"),
            bucket = "${if (add) "PUT" else "DELETE"} /guilds/$guildId/members/{user}/roles/{role}",
        ).orThrow()
        return ok(if (add) "role $roleId granted to $userId" else "role $roleId revoked from $userId")
    }

    // -----------------------------------------------------------------------
    // Gateway
    // -----------------------------------------------------------------------

    /**
     * Connects to the gateway and dispatches events to [onEvent] until the calling
     * coroutine is cancelled. Reconnects and resumes on its own; only fatal
     * conditions (bad token, disallowed intents) propagate out.
     *
     * [intents] is the gateway intents bitfield. Privileged intents must also be
     * enabled for the application in the developer portal, see [DiscordDevPortal].
     */
    suspend fun startGateway(
        intents: Int,
        onEvent: suspend (DiscordGatewayEvent) -> Unit,
        onError: (Throwable) -> Unit = {},
    ) {
        DiscordGateway(
            client = client,
            intents = intents,
            useToken = { block -> withToken { token -> block(token) } },
            fetchGatewayUrl = {
                val info: DiscordGatewayInfo = call("GET", listOf("gateway", "bot"), bucket = "GET /gateway/bot").decode()
                info.url
            },
            onEvent = onEvent,
            onError = onError,
        ).run()
    }

    // -----------------------------------------------------------------------
    // Transport
    // -----------------------------------------------------------------------

    internal suspend fun call(
        method: String,
        path: List<String>,
        query: Map<String, String?> = emptyMap(),
        body: JsonElement? = null,
        reason: String? = null,
        bucket: String,
    ): HttpResult {
        val url = base.newBuilder().apply {
            path.forEach { addPathSegment(it) }
            query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
        }.build()

        val request = withToken { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bot $token")
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .apply { reason?.let { header("X-Audit-Log-Reason", it) } }
                .method(method, body?.let { jsonBody(it) } ?: if (method == "GET" || method == "DELETE") null else EmptyBody)
                .build()
        }
        return client.exchange(request, limiters.bucket(bucket))
    }

    internal suspend fun <T> withToken(block: suspend (String) -> T): T {
        val vault = vault ?: error("discord integration is not connected")
        val grant = grant ?: error("discord integration is not connected")
        require(grant.isValid()) { "grant for '${grant.capabilityId}' has expired" }
        return vault.withSecret(tokenKey, grant) { bytes -> block(String(bytes, Charsets.UTF_8)) }
    }
}

/**
 * Gateway session state machine: HELLO, heartbeat, IDENTIFY or RESUME, dispatch.
 *
 * Deliberately a skeleton — it maintains the connection and hands raw events out.
 * Caching, sharding and voice are out of scope and would belong in a layer above.
 */
internal class DiscordGateway(
    client: OkHttpClient,
    private val intents: Int,
    private val useToken: suspend (suspend (String) -> Unit) -> Unit,
    private val fetchGatewayUrl: suspend () -> String,
    private val onEvent: suspend (DiscordGatewayEvent) -> Unit,
    private val onError: (Throwable) -> Unit,
) {

    /** Websockets need the call and read timeouts off; everything else is inherited. */
    private val wsClient: OkHttpClient = client.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var sessionId: String? = null

    @Volatile private var resumeGatewayUrl: String? = null

    @Volatile private var lastSequence: Int? = null

    @Volatile private var awaitingAck = false

    private class FatalGatewayException(val closeCode: Int, message: String) : IllegalStateException(message)

    private sealed interface Frame {
        @JvmInline value class Text(val text: String) : Frame
        data class Closed(val code: Int, val reason: String) : Frame
        data class Failed(val cause: Throwable) : Frame
    }

    suspend fun run() {
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            try {
                runSession(resumeGatewayUrl ?: fetchGatewayUrl())
                attempt = 0
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (fatal: FatalGatewayException) {
                throw fatal
            } catch (e: Exception) {
                onError(e)
            }
            delay(reconnectDelayMillis(attempt++))
        }
    }

    private suspend fun runSession(gatewayUrl: String) = coroutineScope {
        val frames = Channel<Frame>(Channel.UNLIMITED)
        val request = Request.Builder()
            .url("$gatewayUrl?v=10&encoding=json")
            .build()

        val socket = wsClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    frames.trySend(Frame.Text(text))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    frames.trySend(Frame.Closed(code, reason))
                    frames.close()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    frames.trySend(Frame.Failed(t))
                    frames.close()
                }
            },
        )

        var heartbeat: Job? = null
        awaitingAck = false
        try {
            for (frame in frames) {
                when (frame) {
                    is Frame.Failed -> throw IllegalStateException("gateway socket failed", frame.cause)
                    is Frame.Closed -> {
                        if (frame.code in FATAL_CLOSE_CODES) {
                            sessionId = null
                            resumeGatewayUrl = null
                            throw FatalGatewayException(frame.code, "gateway closed ${frame.code}: ${frame.reason}")
                        }
                        return@coroutineScope
                    }

                    is Frame.Text -> {
                        val payload = SororaJson.decodeFromString<GatewayPayload>(frame.text)
                        payload.s?.let { lastSequence = it }
                        when (payload.op) {
                            OP_HELLO -> {
                                val hello = payload.d?.let { SororaJson.decodeFromJsonElement(GatewayHello.serializer(), it) }
                                    ?: throw IllegalStateException("HELLO without payload")
                                heartbeat?.cancel()
                                heartbeat = launch { heartbeatLoop(socket, hello.heartbeatInterval) }
                                if (sessionId != null) sendResume(socket) else sendIdentify(socket)
                            }

                            OP_HEARTBEAT -> sendHeartbeat(socket)
                            OP_HEARTBEAT_ACK -> awaitingAck = false
                            OP_RECONNECT -> return@coroutineScope
                            OP_INVALID_SESSION -> {
                                val resumable = (payload.d as? JsonPrimitive)?.booleanOrNull ?: false
                                if (!resumable) {
                                    sessionId = null
                                    resumeGatewayUrl = null
                                }
                                delay(Random.nextLong(1_000, 5_000))
                                return@coroutineScope
                            }

                            OP_DISPATCH -> {
                                val type = payload.t ?: return@coroutineScope
                                if (type == "READY") {
                                    val ready = payload.d?.let {
                                        SororaJson.decodeFromJsonElement(GatewayReady.serializer(), it)
                                    }
                                    sessionId = ready?.sessionId
                                    resumeGatewayUrl = ready?.resumeGatewayUrl
                                }
                                onEvent(DiscordGatewayEvent(type, payload.s, payload.d ?: JsonObject(emptyMap())))
                            }
                        }
                    }
                }
            }
        } finally {
            heartbeat?.cancel()
            socket.cancel()
            frames.close()
        }
    }

    private suspend fun heartbeatLoop(socket: WebSocket, intervalMillis: Long) {
        // First beat is jittered so a fleet of clients does not synchronise.
        delay((intervalMillis * Random.nextDouble(0.0, 1.0)).toLong())
        while (currentCoroutineContext().isActive) {
            if (awaitingAck) {
                socket.close(4000, "heartbeat not acknowledged")
                return
            }
            awaitingAck = true
            sendHeartbeat(socket)
            delay(intervalMillis)
        }
    }

    private fun sendHeartbeat(socket: WebSocket) {
        val payload = buildJsonObject {
            put("op", OP_HEARTBEAT)
            lastSequence?.let { put("d", it) }
        }
        socket.send(payload.toString())
    }

    private suspend fun sendIdentify(socket: WebSocket) = useToken { token ->
        val payload = buildJsonObject {
            put("op", OP_IDENTIFY)
            put(
                "d",
                buildJsonObject {
                    put("token", token)
                    put("intents", intents)
                    put(
                        "properties",
                        buildJsonObject {
                            put("os", "android")
                            put("browser", "sorora-mechanica")
                            put("device", "sorora-mechanica")
                        },
                    )
                },
            )
        }
        socket.send(payload.toString())
    }

    private suspend fun sendResume(socket: WebSocket) = useToken { token ->
        val payload = buildJsonObject {
            put("op", OP_RESUME)
            put(
                "d",
                buildJsonObject {
                    put("token", token)
                    put("session_id", sessionId ?: "")
                    put("seq", lastSequence ?: 0)
                },
            )
        }
        socket.send(payload.toString())
    }

    private fun reconnectDelayMillis(attempt: Int): Long =
        (1_000L shl attempt.coerceAtMost(5)).coerceAtMost(60_000L) + Random.nextLong(0, 500)

    private companion object {
        const val OP_DISPATCH = 0
        const val OP_HEARTBEAT = 1
        const val OP_IDENTIFY = 2
        const val OP_RESUME = 6
        const val OP_RECONNECT = 7
        const val OP_INVALID_SESSION = 9
        const val OP_HELLO = 10
        const val OP_HEARTBEAT_ACK = 11

        /** Close codes that reconnecting cannot fix. */
        val FATAL_CLOSE_CODES = setOf(4004, 4010, 4011, 4012, 4013, 4014)
    }
}

// ---------------------------------------------------------------------------
// Payloads
// ---------------------------------------------------------------------------

@Serializable
internal data class GatewayPayload(
    val op: Int,
    val d: JsonElement? = null,
    val s: Int? = null,
    val t: String? = null,
)

@Serializable
internal data class GatewayHello(
    @SerialName("heartbeat_interval") val heartbeatInterval: Long,
)

@Serializable
internal data class GatewayReady(
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("resume_gateway_url") val resumeGatewayUrl: String? = null,
    val user: DiscordUser? = null,
)

@Serializable
internal data class DiscordGatewayInfo(
    val url: String,
    val shards: Int = 1,
)

@Serializable
internal data class DiscordUser(
    val id: String,
    val username: String,
    val discriminator: String? = null,
    @SerialName("global_name") val globalName: String? = null,
    val bot: Boolean = false,
    val avatar: String? = null,
)

@Serializable
internal data class DiscordMessage(
    val id: String,
    @SerialName("channel_id") val channelId: String,
    val content: String = "",
    val author: DiscordUser? = null,
    val timestamp: String? = null,
    @SerialName("edited_timestamp") val editedTimestamp: String? = null,
    val pinned: Boolean = false,
    val tts: Boolean = false,
    val mentions: List<DiscordUser> = emptyList(),
    val attachments: List<DiscordAttachment> = emptyList(),
)

@Serializable
internal data class DiscordAttachment(
    val id: String,
    val filename: String,
    val size: Long = 0,
    val url: String? = null,
    @SerialName("content_type") val contentType: String? = null,
)

@Serializable
internal data class DiscordGuild(
    val id: String,
    val name: String,
    val owner: Boolean = false,
    val permissions: String? = null,
    val icon: String? = null,
)

@Serializable
internal data class DiscordChannel(
    val id: String,
    val type: Int,
    val name: String? = null,
    @SerialName("guild_id") val guildId: String? = null,
    val topic: String? = null,
    val nsfw: Boolean = false,
    @SerialName("parent_id") val parentId: String? = null,
    val position: Int? = null,
)

@Serializable
internal data class DiscordRole(
    val id: String,
    val name: String,
    val color: Int = 0,
    val hoist: Boolean = false,
    val position: Int = 0,
    val permissions: String = "0",
    val managed: Boolean = false,
    val mentionable: Boolean = false,
)
