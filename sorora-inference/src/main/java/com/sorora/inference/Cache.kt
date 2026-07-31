package com.sorora.inference

import com.sorora.core.Digests
import java.util.LinkedHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Replays a byte-identical request. The cheapest possible rung: zero tokens, zero
 * latency, zero risk of a different answer.
 */
class ExactCache(private val maxEntries: Int = 512) {

    private val lock = ReentrantLock()
    private val entries = object : LinkedHashMap<String, InferenceResponse>(64, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, InferenceResponse>?
        ): Boolean = size > maxEntries
    }

    fun get(request: InferenceRequest): InferenceResponse? =
        lock.withLock { entries[key(request)] }

    fun put(request: InferenceRequest, response: InferenceResponse) =
        lock.withLock { entries[key(request)] = response; Unit }

    fun clear() = lock.withLock { entries.clear() }

    fun size(): Int = lock.withLock { entries.size }

    private fun key(request: InferenceRequest): String {
        val canonical = buildString {
            for (m in request.messages) {
                append(m.role.name).append(FIELD_SEP)
                append(m.content).append(RECORD_SEP)
            }
            append("tools=").append(request.tools.joinToString(",") { it.name }).append(RECORD_SEP)
            append("max=").append(request.maxTokens).append(RECORD_SEP)
            append("temp=").append(request.temperature)
        }
        return Digests.hex(Digests.SHA_256, canonical.toByteArray())
    }

    private companion object {
        /** Separators no message body can contain, so content cannot forge a boundary. */
        const val FIELD_SEP = '\u001E'
        const val RECORD_SEP = '\u001F'
    }
}

/**
 * Serves a request whose embedding is close enough to one already answered.
 *
 * This trades correctness for cost, so it is deliberately hard to hit. Three guards:
 *
 *  - Requests carrying tools are never served from here. A near-miss that returns
 *    the wrong tool call is a worse failure than paying for the tokens.
 *  - Work the caller marked [RouteHints.disposable] — drafts, scaffolding, anything
 *    whose output gets checked downstream anyway — clears at [disposableThreshold].
 *  - Everything else must clear [strictThreshold], which is high enough that a hit
 *    means the two requests were near-identical rather than merely on-topic.
 */
class SemanticCache(
    private val embedder: Embedder,
    private val strictThreshold: Double = 0.99,
    private val disposableThreshold: Double = 0.95,
    private val maxEntries: Int = 256,
) {
    private data class Entry(
        val embedding: FloatArray,
        val response: InferenceResponse,
    )

    private val lock = ReentrantLock()
    private val entries = ArrayDeque<Entry>()

    suspend fun get(request: InferenceRequest): InferenceResponse? {
        if (request.tools.isNotEmpty()) return null
        val probe = embedder.embed(listOf(queryText(request))).firstOrNull() ?: return null

        val floor = if (request.hints.disposable) disposableThreshold else strictThreshold
        val snapshot = lock.withLock { entries.toList() }
        var best: Entry? = null
        var bestScore = floor

        for (entry in snapshot) {
            val score = cosine(probe, entry.embedding)
            if (score >= bestScore) {
                bestScore = score
                best = entry
            }
        }
        return best?.response
    }

    suspend fun put(request: InferenceRequest, response: InferenceResponse) {
        if (request.tools.isNotEmpty()) return
        val embedding = embedder.embed(listOf(queryText(request))).firstOrNull() ?: return
        lock.withLock {
            entries.addLast(Entry(embedding, response))
            while (entries.size > maxEntries) entries.removeFirst()
        }
    }

    fun clear() = lock.withLock { entries.clear() }

    /** Only the trailing user turn drives similarity; system prompts drown the signal. */
    private fun queryText(request: InferenceRequest): String =
        request.messages.lastOrNull { it.role == Role.USER }?.content
            ?: request.messages.joinToString("\n") { it.content }

    companion object {
        fun cosine(a: FloatArray, b: FloatArray): Double {
            if (a.size != b.size) return 0.0
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (i in a.indices) {
                dot += a[i] * b[i]
                na += a[i] * a[i]
                nb += b[i] * b[i]
            }
            if (na == 0.0 || nb == 0.0) return 0.0
            return dot / (Math.sqrt(na) * Math.sqrt(nb))
        }
    }
}
