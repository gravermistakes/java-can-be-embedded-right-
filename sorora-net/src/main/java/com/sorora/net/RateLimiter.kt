package com.sorora.net

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import java.util.concurrent.ConcurrentHashMap

/**
 * A cooperative, header-driven rate limiter.
 *
 * It does two things: it spaces requests by [minIntervalMillis], and it parks the
 * caller when a platform tells us to back off. It is deliberately *not* a token
 * bucket — the servers we talk to publish their own budget in response headers, so
 * the honest strategy is to obey those and otherwise stay out of the way.
 *
 * A limiter may delegate to a [parent], which is how a per-route bucket cooperates
 * with a per-connection global limit (Discord's model). Acquiring a child acquires
 * the parent first.
 */
class RateLimiter(
    private val minIntervalMillis: Long = 0L,
    private val parent: RateLimiter? = null,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    private val mutex = Mutex()
    private var nextAllowedAt: Long = 0L

    /** Suspends until this limiter (and any [parent]) permits another request. */
    suspend fun acquire() {
        parent?.acquire()
        while (true) {
            val waitFor = mutex.withLock {
                val t = now()
                if (t >= nextAllowedAt) {
                    nextAllowedAt = t + minIntervalMillis
                    NO_WAIT
                } else {
                    nextAllowedAt - t
                }
            }
            if (waitFor == NO_WAIT) return
            delay(waitFor)
        }
    }

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        return block()
    }

    /** Extends the block window; never shortens an existing one. */
    suspend fun backOffUntil(epochMillis: Long) = mutex.withLock {
        if (epochMillis > nextAllowedAt) nextAllowedAt = epochMillis
    }

    suspend fun backOffFor(millis: Long) {
        if (millis > 0) backOffUntil(now() + millis)
    }

    /**
     * Applies whatever budget information [headers] carries. Understands `Retry-After`
     * (delta-seconds or HTTP-date), the `X-RateLimit-*` family used by GitHub and
     * Discord, and the draft `RateLimit-*` family used by GitLab.
     *
     * When the response is scoped globally (Discord's `X-RateLimit-Scope: global`) the
     * back-off is applied to the [parent] instead of this bucket.
     */
    suspend fun observe(headers: Headers, statusCode: Int = 200) {
        val global = headers["X-RateLimit-Global"]?.equals("true", ignoreCase = true) == true ||
            headers["X-RateLimit-Scope"]?.equals("global", ignoreCase = true) == true
        val target = if (global && parent != null) parent else this

        retryAfterMillis(headers)?.let { millis ->
            target.backOffFor(millis)
            return
        }

        // Only pre-emptively park when the platform says the budget is spent. Doing it
        // earlier would serialise perfectly legal concurrent traffic.
        val remaining = headers["X-RateLimit-Remaining"] ?: headers["RateLimit-Remaining"]
        if (statusCode == 429 || remaining?.toDoubleOrNull()?.let { it <= 0.0 } == true) {
            resetMillis(headers)?.let { target.backOffFor(it) }
                ?: target.backOffFor(DEFAULT_BACKOFF_MILLIS)
        }
    }

    private fun retryAfterMillis(headers: Headers): Long? {
        val raw = headers["Retry-After"] ?: return null
        raw.trim().toDoubleOrNull()?.let { return (it * 1000).toLong() }
        val date = headers.getDate("Retry-After") ?: return null
        return (date.time - now()).coerceAtLeast(0L)
    }

    /**
     * `*-Reset-After` is always a delta. `*-Reset` is a delta in the IETF draft and an
     * absolute epoch in GitHub's implementation, so it is disambiguated by magnitude:
     * anything past [EPOCH_THRESHOLD_SECONDS] cannot plausibly be a delta.
     */
    private fun resetMillis(headers: Headers): Long? {
        headers["X-RateLimit-Reset-After"]?.toDoubleOrNull()?.let { return (it * 1000).toLong() }
        val reset = (headers["X-RateLimit-Reset"] ?: headers["RateLimit-Reset"])?.toDoubleOrNull()
            ?: return null
        return if (reset > EPOCH_THRESHOLD_SECONDS) {
            ((reset * 1000).toLong() - now()).coerceAtLeast(0L)
        } else {
            (reset * 1000).toLong()
        }
    }

    private companion object {
        const val NO_WAIT = -1L
        const val DEFAULT_BACKOFF_MILLIS = 1_000L
        const val EPOCH_THRESHOLD_SECONDS = 1_000_000_000.0
    }
}

/**
 * Per-route limiters sharing one global parent. Bucket keys should be route
 * *templates* (`GET /channels/{id}/messages`) plus the platform's major parameter,
 * never fully-substituted paths, or the map grows without bound.
 */
class RateLimiterRegistry(
    private val minIntervalMillis: Long = 0L,
    globalMinIntervalMillis: Long = 0L,
) {
    val global = RateLimiter(globalMinIntervalMillis)
    private val buckets = ConcurrentHashMap<String, RateLimiter>()

    fun bucket(key: String): RateLimiter =
        buckets.getOrPut(key) { RateLimiter(minIntervalMillis, parent = global) }
}
