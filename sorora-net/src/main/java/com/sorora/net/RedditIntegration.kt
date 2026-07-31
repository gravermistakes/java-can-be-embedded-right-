package com.sorora.net

import com.sorora.core.Capability
import com.sorora.core.CostTier
import com.sorora.core.Grant
import com.sorora.core.Health
import com.sorora.core.Integration
import com.sorora.core.SecretVault
import com.sorora.core.ToolSpec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Which OAuth2 grant the vault is provisioned for.
 *
 * Reddit's "script" apps authenticate as their owner with a password grant;
 * "installed" apps have no client secret and either carry a refresh token from a
 * prior authorisation or run unauthenticated as the app itself.
 */
enum class RedditAuthMode {
    /** Password grant. Needs client id, client secret, username, password. */
    SCRIPT,

    /** Refresh-token grant. Needs client id and a stored refresh token. */
    INSTALLED_REFRESH,

    /** Anonymous installed-client grant. Read-only in practice. */
    INSTALLED_ANONYMOUS,
}

/**
 * Reddit OAuth2 API.
 *
 * The long-lived credentials stay in the vault; the short-lived access token is
 * minted on demand, cached until just before expiry and refreshed single-flight.
 *
 * Installed apps have no client secret, but the token endpoint still requires an
 * empty password in the Basic header — so store an empty value under
 * [clientSecretKey] rather than leaving the key absent.
 *
 * [userAgent] must be distinctive: Reddit throttles generic and shared agents hard,
 * and its own guidance is `platform:app-id:version (by /u/username)`.
 */
class RedditIntegration(
    private val client: OkHttpClient = SororaHttp.shared,
    apiBaseUrl: String = "https://oauth.reddit.com",
    tokenEndpointUrl: String = "https://www.reddit.com/api/v1/access_token",
    private val mode: RedditAuthMode = RedditAuthMode.SCRIPT,
    private val clientIdKey: String = "reddit.client_id",
    private val clientSecretKey: String = "reddit.client_secret",
    private val usernameKey: String = "reddit.username",
    private val passwordKey: String = "reddit.password",
    private val refreshTokenKey: String = "reddit.refresh_token",
    private val deviceId: String = "DO_NOT_TRACK_THIS_DEVICE",
    private val userAgent: String = "android:com.sorora.mechanica:1.0 (by /u/sorora)",
    private val expectedCapability: String = Capability.NET_REDDIT.id,
) : Integration {

    override val id: String = "reddit"

    val costTier: CostTier = CostTier.FREE_API

    private val base: HttpUrl = apiBaseUrl.trimEnd('/').toHttpUrl()
    private val tokenEndpoint: HttpUrl = tokenEndpointUrl.toHttpUrl()
    private val limiter = RateLimiter(minIntervalMillis = 1_000)
    private val tokenLimiter = RateLimiter(minIntervalMillis = 1_000)
    private val credential = EphemeralCredential()

    private var vault: SecretVault? = null
    private var grant: Grant? = null

    override suspend fun connect(vault: SecretVault, grant: Grant) {
        require(grant.capabilityId == expectedCapability) {
            "expected capability '$expectedCapability', got '${grant.capabilityId}'"
        }
        this.vault = vault
        this.grant = grant
        credential.invalidate()
    }

    override suspend fun health(): Health = try {
        val result = call("GET", listOf("api", "v1", "me"))
        if (result.isSuccess) {
            val me: RedditMe = SororaJson.decodeFromString(result.body)
            Health(true, "authenticated as u/${me.name} (${mode.name.lowercase()})")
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
            "reddit_list_subreddit",
            "List posts in a subreddit.",
            jsonSchema {
                string("subreddit", "Subreddit name without the 'r/' prefix.", required = true)
                string("sort", "Listing to read.", enum = listOf("hot", "new", "top", "rising", "controversial"), default = "hot")
                string("time", "Time window; only meaningful for 'top' and 'controversial'.", enum = listOf("hour", "day", "week", "month", "year", "all"))
                integer("limit", "How many posts to return.", min = 1, max = 100, default = 25)
                string("after", "Fullname to page after, e.g. 't3_abc123'.")
            },
        ),
        ToolSpec(
            "reddit_read_comments",
            "Read a post and its comment tree. 'more' nodes are returned unexpanded, carrying the child ids.",
            jsonSchema {
                string("subreddit", "Subreddit name without the 'r/' prefix.", required = true)
                string("post_id", "Post id with or without the 't3_' prefix.", required = true)
                string("sort", "Comment sort order.", enum = listOf("confidence", "top", "new", "controversial", "old", "qa"), default = "confidence")
                integer("limit", "Maximum comments to fetch.", min = 1, max = 500, default = 100)
                integer("depth", "Maximum tree depth to descend.", min = 1, max = 20)
            },
        ),
        ToolSpec(
            "reddit_submit_post",
            "Submit a new post. A self post needs 'text'; a link post needs 'url'.",
            jsonSchema {
                string("subreddit", "Target subreddit without the 'r/' prefix.", required = true)
                string("title", "Post title, up to 300 characters.", required = true)
                string("kind", "Post kind.", enum = listOf("self", "link"), default = "self")
                string("text", "Body in Markdown, for self posts.")
                string("url", "Target URL, for link posts.")
                string("flair_id", "Flair template id, where the subreddit requires one.")
                boolean("nsfw", "Mark as NSFW.", default = false)
                boolean("spoiler", "Mark as a spoiler.", default = false)
                boolean("send_replies", "Send reply notifications to the author's inbox.", default = true)
            },
        ),
        ToolSpec(
            "reddit_reply",
            "Reply to a post or comment.",
            jsonSchema {
                string("parent_fullname", "Fullname of the thing to reply to, e.g. 't3_abc' for a post or 't1_def' for a comment.", required = true)
                string("text", "Reply body in Markdown.", required = true)
            },
        ),
        ToolSpec(
            "reddit_vote",
            "Vote on a post or comment. Reddit requires votes to be human-initiated, so only call this on explicit instruction.",
            jsonSchema {
                string("fullname", "Fullname of the thing to vote on, e.g. 't3_abc'.", required = true)
                integer("direction", "1 upvote, 0 clear the vote, -1 downvote.", min = -1, max = 1, required = true)
            },
        ),
    )

    override suspend fun invoke(name: String, args: JsonObject): JsonElement = when (name) {
        "reddit_list_subreddit" -> listSubreddit(args)
        "reddit_read_comments" -> readComments(args)
        "reddit_submit_post" -> submitPost(args)
        "reddit_reply" -> reply(args)
        "reddit_vote" -> vote(args)
        else -> throw IllegalArgumentException("unknown tool '$name' for integration '$id'")
    }

    // -----------------------------------------------------------------------
    // Implementations
    // -----------------------------------------------------------------------

    private suspend fun listSubreddit(args: JsonObject): JsonElement {
        val sort = args.strOrNull("sort") ?: "hot"
        val result = call(
            "GET",
            listOf("r", args.str("subreddit"), sort),
            query = mapOf(
                "limit" to (args.intOrNull("limit") ?: 25).toString(),
                "after" to args.strOrNull("after"),
                "t" to args.strOrNull("time"),
                "raw_json" to "1",
            ),
        ).orThrow()

        val listing: RedditListing = SororaJson.decodeFromString(result.body)
        val posts = listing.data.children.mapNotNull { thing ->
            if (thing.kind != KIND_LINK) null
            else SororaJson.decodeFromJsonElement(RedditLink.serializer(), thing.data)
        }
        return buildJsonObject {
            put("after", listing.data.after ?: "")
            put("posts", SororaJson.encodeToJsonElement(posts))
        }
    }

    private suspend fun readComments(args: JsonObject): JsonElement {
        val postId = args.str("post_id").removePrefix("${KIND_LINK}_")
        val result = call(
            "GET",
            listOf("r", args.str("subreddit"), "comments", postId),
            query = mapOf(
                "sort" to (args.strOrNull("sort") ?: "confidence"),
                "limit" to (args.intOrNull("limit") ?: 100).toString(),
                "depth" to args.intOrNull("depth")?.toString(),
                "raw_json" to "1",
            ),
        ).orThrow()

        // The comments endpoint answers with a two-element array: the post, then the tree.
        val listings: List<RedditListing> = SororaJson.decodeFromString(result.body)
        val post = listings.firstOrNull()?.data?.children?.firstOrNull()
            ?.let { SororaJson.decodeFromJsonElement(RedditLink.serializer(), it.data) }
        val comments = listings.getOrNull(1)?.data?.children.orEmpty().mapNotNull(::normalizeNode)

        return buildJsonObject {
            put("post", post?.let { SororaJson.encodeToJsonElement(it) } ?: JsonObject(emptyMap()))
            put("comments", JsonArray(comments))
        }
    }

    private suspend fun submitPost(args: JsonObject): JsonElement {
        val kind = args.strOrNull("kind") ?: "self"
        val form = FormBody.Builder()
            .add("api_type", "json")
            .add("sr", args.str("subreddit"))
            .add("title", args.str("title"))
            .add("kind", kind)
            .apply {
                when (kind) {
                    "self" -> add("text", args.strOrNull("text") ?: "")
                    "link" -> add(
                        "url",
                        args.strOrNull("url")
                            ?: throw IllegalArgumentException("a link post requires 'url'"),
                    )
                    else -> throw IllegalArgumentException("kind must be 'self' or 'link'")
                }
                args.strOrNull("flair_id")?.let { add("flair_id", it) }
                add("nsfw", args.bool("nsfw", false).toString())
                add("spoiler", args.bool("spoiler", false).toString())
                add("sendreplies", args.bool("send_replies", true).toString())
            }
            .build()

        return unwrapApiResponse(call("POST", listOf("api", "submit"), form = form).orThrow())
    }

    private suspend fun reply(args: JsonObject): JsonElement {
        val form = FormBody.Builder()
            .add("api_type", "json")
            .add("thing_id", args.str("parent_fullname"))
            .add("text", args.str("text"))
            .build()
        return unwrapApiResponse(call("POST", listOf("api", "comment"), form = form).orThrow())
    }

    private suspend fun vote(args: JsonObject): JsonElement {
        val direction = args.int("direction")
        require(direction in -1..1) { "direction must be -1, 0 or 1" }
        val form = FormBody.Builder()
            .add("id", args.str("fullname"))
            .add("dir", direction.toString())
            .add("rank", "10")
            .build()
        call("POST", listOf("api", "vote"), form = form).orThrow()
        return ok("vote $direction recorded on ${args.str("fullname")}")
    }

    // -----------------------------------------------------------------------
    // Response shaping
    // -----------------------------------------------------------------------

    /** Turns one `t1`/`more` child into a compact node, recursing through `replies`. */
    private fun normalizeNode(thing: RedditThing): JsonObject? = when (thing.kind) {
        KIND_COMMENT -> {
            val comment = SororaJson.decodeFromJsonElement(RedditComment.serializer(), thing.data)
            buildJsonObject {
                put("kind", "comment")
                put("id", comment.name)
                put("author", comment.author)
                put("body", comment.body ?: "")
                put("score", comment.score)
                put("created_utc", comment.createdUtc)
                comment.permalink?.let { put("permalink", it) }
                put("stickied", comment.stickied)
                val children = (comment.replies as? JsonObject)
                    ?.let { SororaJson.decodeFromJsonElement(RedditListing.serializer(), it) }
                    ?.data?.children.orEmpty()
                    .mapNotNull(::normalizeNode)
                if (children.isNotEmpty()) put("replies", JsonArray(children))
            }
        }

        KIND_MORE -> {
            val more = SororaJson.decodeFromJsonElement(RedditMore.serializer(), thing.data)
            buildJsonObject {
                put("kind", "more")
                put("count", more.count)
                put("parent_id", more.parentId)
                put("children", buildJsonArray { more.children.forEach { add(it) } })
            }
        }

        else -> null
    }

    /** `api_type=json` responses hide failures in a 200; surface them as exceptions. */
    private fun unwrapApiResponse(result: HttpResult): JsonElement {
        val envelope: RedditApiEnvelope = SororaJson.decodeFromString(result.body)
        val errors = envelope.json?.errors.orEmpty()
        if (errors.isNotEmpty()) {
            throw IllegalStateException("reddit rejected the request: " + errors.joinToString("; ") { it.joinToString(" ") })
        }
        return envelope.json?.data ?: ok()
    }

    // -----------------------------------------------------------------------
    // Transport
    // -----------------------------------------------------------------------

    private suspend fun call(
        method: String,
        path: List<String>,
        query: Map<String, String?> = emptyMap(),
        form: FormBody? = null,
    ): HttpResult {
        val url = base.newBuilder().apply {
            path.forEach { addPathSegment(it) }
            query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
        }.build()

        val request = withAccessToken { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .method(method, form ?: if (method == "GET") null else EmptyBody)
                .build()
        }
        val result = client.exchange(request, limiter)
        // A revoked or expired token should not poison every later call.
        if (result.code == 401) credential.invalidate()
        return result
    }

    private suspend fun <T> withAccessToken(block: suspend (String) -> T): T =
        credential.use({ mintAccessToken() }) { bytes -> block(String(bytes, Charsets.UTF_8)) }

    /**
     * Exchanges vault credentials for an access token. Runs under the credential's
     * refresh lock, so concurrent callers make one token request between them.
     */
    private suspend fun mintAccessToken(): EphemeralCredential.Refreshed =
        secret(clientIdKey) { clientId ->
            secret(clientSecretKey) { clientSecret ->
                val form = when (mode) {
                    RedditAuthMode.SCRIPT -> secret(usernameKey) { username ->
                        secret(passwordKey) { password ->
                            FormBody.Builder()
                                .add("grant_type", "password")
                                .add("username", username)
                                .add("password", password)
                                .build()
                        }
                    }

                    RedditAuthMode.INSTALLED_REFRESH -> secret(refreshTokenKey) { refreshToken ->
                        FormBody.Builder()
                            .add("grant_type", "refresh_token")
                            .add("refresh_token", refreshToken)
                            .build()
                    }

                    RedditAuthMode.INSTALLED_ANONYMOUS -> FormBody.Builder()
                        .add("grant_type", "https://oauth.reddit.com/grants/installed_client")
                        .add("device_id", deviceId)
                        .build()
                }

                val request = Request.Builder()
                    .url(tokenEndpoint)
                    .header("Authorization", Credentials.basic(clientId, clientSecret))
                    .header("User-Agent", userAgent)
                    .post(form)
                    .build()

                val result = client.exchange(request, tokenLimiter).orThrow()
                val token: RedditToken = SororaJson.decodeFromString(result.body)
                check(token.accessToken.isNotEmpty()) { "reddit returned an empty access token" }
                EphemeralCredential.Refreshed(
                    secret = token.accessToken.toByteArray(Charsets.UTF_8),
                    expiresAtMillis = System.currentTimeMillis() + token.expiresIn * 1_000L,
                )
            }
        }

    private suspend fun <T> secret(key: String, block: suspend (String) -> T): T {
        val vault = vault ?: error("reddit integration is not connected")
        val grant = grant ?: error("reddit integration is not connected")
        require(grant.isValid()) { "grant for '${grant.capabilityId}' has expired" }
        return vault.withSecret(key, grant) { bytes -> block(String(bytes, Charsets.UTF_8)) }
    }

    private companion object {
        const val KIND_LINK = "t3"
        const val KIND_COMMENT = "t1"
        const val KIND_MORE = "more"
    }
}

// ---------------------------------------------------------------------------
// Payloads
// ---------------------------------------------------------------------------

@Serializable
internal data class RedditToken(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String = "bearer",
    @SerialName("expires_in") val expiresIn: Long = 3600,
    val scope: String = "",
    @SerialName("refresh_token") val refreshToken: String? = null,
)

@Serializable
internal data class RedditMe(
    val name: String,
    val id: String? = null,
    @SerialName("total_karma") val totalKarma: Int = 0,
    @SerialName("is_mod") val isMod: Boolean = false,
)

@Serializable
internal data class RedditThing(
    val kind: String,
    val data: JsonElement,
)

@Serializable
internal data class RedditListing(
    val kind: String? = null,
    val data: RedditListingData = RedditListingData(),
)

@Serializable
internal data class RedditListingData(
    val after: String? = null,
    val before: String? = null,
    val dist: Int? = null,
    val children: List<RedditThing> = emptyList(),
)

@Serializable
internal data class RedditLink(
    val id: String,
    val name: String,
    val title: String,
    val author: String = "",
    val subreddit: String = "",
    val permalink: String = "",
    val url: String? = null,
    val selftext: String = "",
    val score: Int = 0,
    @SerialName("upvote_ratio") val upvoteRatio: Double = 0.0,
    @SerialName("num_comments") val numComments: Int = 0,
    @SerialName("created_utc") val createdUtc: Double = 0.0,
    @SerialName("over_18") val over18: Boolean = false,
    @SerialName("is_self") val isSelf: Boolean = false,
    val stickied: Boolean = false,
    @SerialName("link_flair_text") val linkFlairText: String? = null,
)

@Serializable
internal data class RedditComment(
    val id: String = "",
    val name: String = "",
    val author: String = "",
    val body: String? = null,
    val score: Int = 0,
    @SerialName("created_utc") val createdUtc: Double = 0.0,
    val permalink: String? = null,
    val depth: Int = 0,
    val stickied: Boolean = false,
    /** Either an empty string or a nested listing, so it stays untyped until inspected. */
    val replies: JsonElement? = null,
)

@Serializable
internal data class RedditMore(
    val count: Int = 0,
    @SerialName("parent_id") val parentId: String = "",
    val children: List<String> = emptyList(),
)

@Serializable
internal data class RedditApiEnvelope(
    val json: RedditApiResult? = null,
)

@Serializable
internal data class RedditApiResult(
    val errors: List<List<String>> = emptyList(),
    val data: JsonElement? = null,
)
