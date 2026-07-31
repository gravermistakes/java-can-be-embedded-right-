package com.sorora.inference

import com.sorora.core.CostTier
import com.sorora.core.ToolSpec

enum class Role { SYSTEM, USER, ASSISTANT, TOOL }

data class Message(
    val role: Role,
    val content: String,
    val toolCallId: String? = null,
    val name: String? = null,
)

data class ToolCall(val id: String, val name: String, val argumentsJson: String)

data class Usage(val promptTokens: Int, val completionTokens: Int) {
    val total: Int get() = promptTokens + completionTokens
}

/**
 * What the caller needs, expressed as requirements rather than as a model name.
 * Naming a model defeats the router; describing the job lets it find the cheapest
 * rung that can do it.
 */
data class RouteHints(
    val needsTools: Boolean = false,
    val needsVision: Boolean = false,
    /** Approximate context the request will occupy, in tokens. */
    val contextTokens: Int = 0,
    /** 0.0 accepts anything that parses; 1.0 demands the best available. */
    val minQuality: Double = 0.0,
    /** Hard ceiling for this request. A request that cannot be served under it fails. */
    val maxCostUsd: Double? = null,
    /** Set for work whose output is checked anyway — drafts, embeddings, scaffolding. */
    val disposable: Boolean = false,
)

data class InferenceRequest(
    val messages: List<Message>,
    val tools: List<ToolSpec> = emptyList(),
    val maxTokens: Int = 2048,
    val temperature: Double = 0.7,
    val hints: RouteHints = RouteHints(),
)

data class InferenceResponse(
    val text: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val usage: Usage = Usage(0, 0),
    val providerId: String,
    val tier: CostTier,
    val costUsd: Double = 0.0,
    /** True when this came from a cache rather than the network. */
    val cached: Boolean = false,
)

data class ProviderCapabilities(
    val supportsTools: Boolean,
    val supportsVision: Boolean,
    val maxContextTokens: Int,
    /** Rough capability score in [0,1], used to satisfy [RouteHints.minQuality]. */
    val quality: Double,
)

/**
 * One rung on the ladder.
 *
 * Implementations must be honest in [costPerMTokIn] / [costPerMTokOut] — the router
 * trusts them, and a provider that under-reports its price will win routes it should
 * not.
 */
interface InferenceProvider {
    val id: String
    val tier: CostTier
    val costPerMTokIn: Double
    val costPerMTokOut: Double

    suspend fun capabilities(): ProviderCapabilities

    /** Whether this provider is usable right now — quota, session, weights present. */
    suspend fun available(): Boolean

    suspend fun infer(request: InferenceRequest): InferenceResponse

    fun estimateCost(promptTokens: Int, completionTokens: Int): Double =
        promptTokens / 1_000_000.0 * costPerMTokIn +
            completionTokens / 1_000_000.0 * costPerMTokOut
}

/** Turns text into vectors. Kept separate because the cheapest rung is usually local. */
interface Embedder {
    val id: String
    val dimensions: Int
    suspend fun embed(texts: List<String>): List<FloatArray>
}

class NoProviderAvailable(message: String) : Exception(message)
