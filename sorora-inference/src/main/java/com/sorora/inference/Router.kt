package com.sorora.inference

import com.sorora.core.CostTier
import com.sorora.core.Layer
import com.sorora.core.Organism
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

interface Router {
    suspend fun infer(request: InferenceRequest): InferenceResponse
    fun providers(): List<InferenceProvider>
}

/** One routing decision, kept so METACOGNITION can tell whether it was a good one. */
data class RoutingRecord(
    val providerId: String,
    val tier: CostTier,
    val promptTokens: Int,
    val completionTokens: Int,
    val costUsd: Double,
    val cached: Boolean,
    val escalated: Boolean,
    val timestamp: Long,
)

/**
 * Running account of what thinking has cost.
 *
 * [savedUsd] is the counterfactual: what the same traffic would have cost had every
 * request gone to the most expensive provider on the ladder. It is the number that
 * tells you whether the cheap rungs are earning their complexity.
 */
class CostLedger {
    private val lock = ReentrantLock()
    private val records = ArrayList<RoutingRecord>()
    private val calls = AtomicLong(0)

    var spentUsd: Double = 0.0
        private set

    var savedUsd: Double = 0.0
        private set

    fun record(record: RoutingRecord, ceilingCostUsd: Double) = lock.withLock {
        records.add(record)
        calls.incrementAndGet()
        spentUsd += record.costUsd
        savedUsd += (ceilingCostUsd - record.costUsd).coerceAtLeast(0.0)
    }

    fun callCount(): Long = calls.get()

    fun recent(limit: Int = 100): List<RoutingRecord> = lock.withLock {
        records.takeLast(limit)
    }

    fun byTier(): Map<CostTier, Int> = lock.withLock {
        records.groupingBy { it.tier }.eachCount()
    }
}

/**
 * Routes each request to the cheapest rung that can actually serve it.
 *
 * Order of attempts:
 *  1. exact cache
 *  2. semantic cache (skipped unless the request is [RouteHints.disposable] or the
 *     similarity floor is met — a near-miss answer is worse than no answer for work
 *     that is not going to be checked)
 *  3. providers, cheapest-first, escalating past any that fail
 *
 * Escalation is a failure path, not a quality heuristic: a provider that answers is
 * trusted. Deciding that an answer was *bad* is METACOGNITION's job, after the fact,
 * and it feeds back by adjusting [RouteHints.minQuality] on the next similar request.
 */
class LadderRouter(
    private val providers: List<InferenceProvider>,
    private val organism: Organism,
    private val ledger: CostLedger = CostLedger(),
    private val exactCache: ExactCache = ExactCache(),
    private val semanticCache: SemanticCache? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : Router {

    override fun providers(): List<InferenceProvider> = providers

    val costs: CostLedger get() = ledger

    override suspend fun infer(request: InferenceRequest): InferenceResponse =
        organism.enter(Layer.COGNITION, "infer (${request.messages.size} msgs)") {
            exactCache.get(request)?.let { hit ->
                ledger.record(routing(hit, escalated = false), ceilingCost(request))
                return@enter hit.copy(cached = true)
            }

            semanticCache?.get(request)?.let { hit ->
                ledger.record(routing(hit, escalated = false), ceilingCost(request))
                return@enter hit.copy(cached = true)
            }

            val candidates = eligible(request)
            if (candidates.isEmpty()) {
                throw NoProviderAvailable(
                    "no provider satisfies hints: tools=${request.hints.needsTools}, " +
                        "vision=${request.hints.needsVision}, " +
                        "context=${request.hints.contextTokens}, " +
                        "minQuality=${request.hints.minQuality}"
                )
            }

            var escalated = false
            var lastFailure: Exception? = null

            for (provider in candidates) {
                try {
                    val response = provider.infer(request)
                    exactCache.put(request, response)
                    semanticCache?.put(request, response)
                    ledger.record(routing(response, escalated), ceilingCost(request))
                    organism.witness.record(
                        Layer.METACOGNITION,
                        "routed to ${provider.id} (${provider.tier}) " +
                            "cost=${"%.6f".format(response.costUsd)}" +
                            if (escalated) " after escalation" else ""
                    )
                    return@enter response
                } catch (e: Exception) {
                    lastFailure = e
                    escalated = true
                    organism.witness.record(
                        Layer.METACOGNITION,
                        "provider ${provider.id} failed: ${e.message.orEmpty().take(120)}"
                    )
                }
            }

            throw NoProviderAvailable(
                "every eligible provider failed; last: ${lastFailure?.message}"
            ).apply { lastFailure?.let { initCause(it) } }
        }

    /** Providers that are up, capable of the request, and inside its cost ceiling. */
    private suspend fun eligible(request: InferenceRequest): List<InferenceProvider> {
        val hints = request.hints
        return providers
            .filter { it.available() }
            .filter { provider ->
                val caps = provider.capabilities()
                (!hints.needsTools || caps.supportsTools) &&
                    (!hints.needsVision || caps.supportsVision) &&
                    caps.maxContextTokens >= hints.contextTokens &&
                    caps.quality >= hints.minQuality
            }
            .filter { provider ->
                val ceiling = hints.maxCostUsd ?: return@filter true
                provider.estimateCost(hints.contextTokens, request.maxTokens) <= ceiling
            }
            .sortedWith(
                compareBy(
                    { it.tier.ordinal },
                    { it.estimateCost(hints.contextTokens, request.maxTokens) },
                )
            )
    }

    /** What this request would have cost on the most expensive eligible rung. */
    private suspend fun ceilingCost(request: InferenceRequest): Double =
        providers
            .maxOfOrNull { it.estimateCost(request.hints.contextTokens, request.maxTokens) }
            ?: 0.0

    private fun routing(response: InferenceResponse, escalated: Boolean) = RoutingRecord(
        providerId = response.providerId,
        tier = response.tier,
        promptTokens = response.usage.promptTokens,
        completionTokens = response.usage.completionTokens,
        costUsd = response.costUsd,
        cached = response.cached,
        escalated = escalated,
        timestamp = clock(),
    )
}
