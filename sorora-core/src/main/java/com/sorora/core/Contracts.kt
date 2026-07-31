package com.sorora.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The five phases of the Sorora cycle. These are phases of a loop, not a package
 * hierarchy — a single request walks through several of them, and every transition
 * is witnessed.
 */
enum class Layer {
    /** Ingest: integrations, terminal output, retrieval, sensors. */
    PERCEPTION,

    /** Route, plan, infer. Where money is spent. */
    COGNITION,

    /** Tool invocation and effects on the world. */
    ACTION,

    /** Did it work, what did it cost, which module is underperforming. */
    METACOGNITION,

    /** Capability grants, self-modification gates, the witness chain itself. */
    GOVERNANCE,
}

/**
 * Rungs of the inference ladder, ordered cheapest-first. [Router] implementations
 * are required to preserve this ordering when costs tie.
 */
enum class CostTier {
    /** On-device weights. Zero marginal cost, bounded capability. */
    LOCAL,

    /** A browser session on an account the user already holds. Opt-in per provider. */
    WEB_SESSION,

    /** Free-tier API credentials. Zero cost until quota is exhausted. */
    FREE_API,

    /** Metered. The rung we are trying not to land on. */
    PAID_API,
}

/**
 * A named permission. Capabilities are declared by modules in their manifest and
 * granted individually; there is deliberately no "all" capability.
 */
@JvmInline
value class Capability(val id: String) {
    companion object {
        val NET_GITHUB = Capability("net.github")
        val NET_GITLAB = Capability("net.gitlab")
        val NET_DISCORD = Capability("net.discord")
        val NET_REDDIT = Capability("net.reddit")
        val NET_MATRIX = Capability("net.matrix")
        val SHELL_EXEC = Capability("shell.exec")
        val FS_READ = Capability("fs.read")
        val FS_WRITE = Capability("fs.write")
        val INFER = Capability("infer")
        val RAG_READ = Capability("rag.read")
        val RAG_WRITE = Capability("rag.write")
        val SECRET_READ = Capability("secret.read")

        /** Granting this lets a module change the app. Always human-gated. */
        val SELF_MODIFY = Capability("self.modify")
    }
}

/**
 * A capability held by a specific holder over a specific scope, optionally expiring.
 *
 * [scope] narrows the capability — for `net.github` it might be `repo:owner/name`,
 * for `fs.read` a path prefix. An empty scope means unscoped and should be treated
 * as suspicious by governance policy.
 */
data class Grant(
    val capabilityId: String,
    val scope: String,
    val expiresAt: Long?,
) {
    fun isValid(now: Long = System.currentTimeMillis()): Boolean =
        expiresAt == null || now < expiresAt
}

/**
 * Secret storage. Implementations must never expose a retainable value: callers
 * borrow bytes for the duration of [use] and the implementation is free to zero the
 * buffer afterwards.
 */
interface SecretVault {
    suspend fun <T> withSecret(key: String, grant: Grant, use: suspend (ByteArray) -> T): T
}

/** A tool the agent may call, described well enough for a model to call it correctly. */
data class ToolSpec(
    val name: String,
    val description: String,
    val paramsJsonSchema: String,
)

/** Anything that contributes callable tools to the agent's vocabulary. */
interface ToolProvider {
    fun tools(): List<ToolSpec>

    /** @throws IllegalArgumentException if [name] is not among [tools]. */
    suspend fun invoke(name: String, args: JsonObject): JsonElement
}

data class Health(val ok: Boolean, val detail: String)

/**
 * A connected external platform. Connecting an account does not merely light up a
 * tab — it extends the agent's tool vocabulary, which is why this is a
 * [ToolProvider].
 */
interface Integration : ToolProvider {
    val id: String
    suspend fun connect(vault: SecretVault, grant: Grant)
    suspend fun health(): Health
}
