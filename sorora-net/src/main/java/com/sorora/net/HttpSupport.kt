package com.sorora.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The one JSON configuration the network layer uses.
 *
 * `explicitNulls = false` keeps absent optionals out of request bodies;
 * `encodeDefaults = true` keeps them in tool *results*, so a field that happens to
 * equal its Kotlin default is still visible to the model reading the output.
 */
internal val SororaJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    isLenient = true
    coerceInputValues = true
}

internal val JsonMedia: MediaType = "application/json; charset=utf-8".toMediaType()

/**
 * Default client for integrations constructed without one.
 *
 * It is a single shared instance on purpose: OkHttp's connection pool and dispatcher
 * are the things worth sharing, and an app that wants its own interceptors should
 * pass its client into each integration's constructor instead.
 */
object SororaHttp {
    val shared: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}

/** A non-2xx response that reached us intact. */
class HttpException(
    val status: Int,
    val url: String,
    val bodySnippet: String,
) : IOException("HTTP $status from $url: ${bodySnippet.take(512)}")

internal class HttpResult(
    val code: Int,
    val headers: okhttp3.Headers,
    val body: String,
    val url: String,
) {
    val isSuccess: Boolean get() = code in 200..299

    fun json(): JsonElement =
        if (body.isBlank()) JsonNull else SororaJson.parseToJsonElement(body)

    fun orThrow(): HttpResult =
        if (isSuccess) this else throw HttpException(code, url, body)

    inline fun <reified T> decode(): T = SororaJson.decodeFromString(orThrow().body)
}

/** Bridges [Call] onto coroutines without occupying a thread while in flight. */
internal suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            cont.resume(response)
        }
    })
}

/**
 * Executes [request], honouring [limiter] before and after the call and retrying
 * throttles and transient server faults.
 *
 * A 429 is retried without an extra sleep here — [RateLimiter.observe] has already
 * parked the limiter for exactly as long as the platform asked for.
 */
internal suspend fun OkHttpClient.exchange(
    request: Request,
    limiter: RateLimiter? = null,
    maxRetries: Int = 3,
): HttpResult {
    val url = request.url.toString()
    var attempt = 0
    while (true) {
        limiter?.acquire()
        val result = try {
            newCall(request).await().use { response ->
                val text = withContext(Dispatchers.IO) { response.body?.string().orEmpty() }
                HttpResult(response.code, response.headers, text, url)
            }
        } catch (io: IOException) {
            if (attempt++ >= maxRetries) throw io
            delay(backoffMillis(attempt))
            continue
        }

        limiter?.observe(result.headers, result.code)

        val retryable = result.code == 429 || result.code in 500..599
        if (retryable && attempt++ < maxRetries) {
            if (result.code != 429) delay(backoffMillis(attempt))
            continue
        }
        return result
    }
}

private fun backoffMillis(attempt: Int): Long =
    (250L shl attempt.coerceAtMost(6)).coerceAtMost(15_000L)

internal fun jsonBody(element: JsonElement): RequestBody =
    element.toString().toRequestBody(JsonMedia)

internal val EmptyBody: RequestBody = ByteArray(0).toRequestBody(null)

internal fun decodeBase64(value: String): ByteArray =
    android.util.Base64.decode(value, android.util.Base64.DEFAULT)

// ---------------------------------------------------------------------------
// Tool argument accessors
// ---------------------------------------------------------------------------

private fun JsonObject.primitiveOrNull(name: String): JsonPrimitive? {
    val value = this[name] ?: return null
    if (value is JsonNull) return null
    return value as? JsonPrimitive
        ?: throw IllegalArgumentException("parameter '$name' must be a scalar")
}

internal fun JsonObject.strOrNull(name: String): String? = primitiveOrNull(name)?.content

internal fun JsonObject.str(name: String): String =
    strOrNull(name) ?: throw IllegalArgumentException("missing required parameter '$name'")

internal fun JsonObject.intOrNull(name: String): Int? = primitiveOrNull(name)?.let {
    it.content.toIntOrNull()
        ?: throw IllegalArgumentException("parameter '$name' is not an integer")
}

internal fun JsonObject.int(name: String): Int =
    intOrNull(name) ?: throw IllegalArgumentException("missing required parameter '$name'")

internal fun JsonObject.longOrNull(name: String): Long? = primitiveOrNull(name)?.content?.toLongOrNull()

internal fun JsonObject.boolOrNull(name: String): Boolean? = primitiveOrNull(name)?.booleanOrNull

internal fun JsonObject.bool(name: String, default: Boolean): Boolean = boolOrNull(name) ?: default

internal fun JsonObject.stringsOrNull(name: String): List<String>? =
    this[name]?.takeIf { it !is JsonNull }?.jsonArray?.map { it.jsonPrimitive.content }

internal fun JsonObject.objOrNull(name: String): JsonObject? = this[name] as? JsonObject

internal fun ok(detail: String = "ok"): JsonElement = buildJsonObject {
    put("ok", true)
    put("detail", detail)
}

// ---------------------------------------------------------------------------
// Short-lived derived credentials
// ---------------------------------------------------------------------------

/**
 * Holds an access token minted from a vault secret.
 *
 * The long-lived credential (password, client secret, refresh token) never leaves
 * [com.sorora.core.SecretVault]. What lives here is the short-lived bearer derived
 * from it, kept as a byte array that is zeroed on [invalidate] and refreshed
 * single-flight — concurrent callers share one refresh instead of racing the token
 * endpoint. Nothing outside this class may retain the bytes.
 */
internal class EphemeralCredential(
    private val skewMillis: Long = 30_000L,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()
    private var secret: ByteArray? = null
    private var expiresAt: Long = 0L

    class Refreshed(val secret: ByteArray, val expiresAtMillis: Long)

    suspend fun <T> use(refresh: suspend () -> Refreshed, block: suspend (ByteArray) -> T): T {
        val live = mutex.withLock {
            val held = secret
            if (held != null && now() < expiresAt - skewMillis) {
                held
            } else {
                held?.fill(0)
                val fresh = refresh()
                secret = fresh.secret
                expiresAt = fresh.expiresAtMillis
                fresh.secret
            }
        }
        return block(live)
    }

    suspend fun invalidate() = mutex.withLock {
        secret?.fill(0)
        secret = null
        expiresAt = 0L
    }
}
