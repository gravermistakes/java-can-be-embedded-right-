package com.sorora.modules

import com.sorora.core.Capability
import com.sorora.core.Grant
import com.sorora.core.ToolProvider
import kotlinx.serialization.Serializable

/**
 * Which host runs a module, and therefore how much it can do and how hard it is to
 * approve.
 */
enum class ModuleTier {
    /** QuickJS. Sandboxed, hot-loadable, no compile step. The default. */
    SOFT,

    /** Compiled DEX on the app's own classloader. Full privileges, human-gated. */
    HARD,
}

@Serializable
data class ModuleManifest(
    val id: String,
    val version: String,
    val displayName: String,
    val description: String,
    val tier: ModuleTier,
    /** Capability ids the module is asking for. Anything not listed is not granted. */
    val capabilities: List<String> = emptyList(),
    val entryPoint: String,
    /** Content hash of the source this manifest describes. */
    val sourceHash: String,
) {
    fun requestedCapabilities(): Set<Capability> = capabilities.mapTo(HashSet()) { Capability(it) }
}

/**
 * What a module is handed at load time.
 *
 * A module receives exactly the grants it was approved for and no ambient authority
 * — there is no way to reach the vault, the network, or the shell except through
 * something in [grants].
 */
interface ModuleContext {
    val moduleId: String
    val grants: List<Grant>

    fun grantFor(capability: Capability): Grant? =
        grants.firstOrNull { it.capabilityId == capability.id && it.isValid() }

    fun log(message: String)
}

/** A loaded, running module. */
interface SororaModule : ToolProvider {
    val manifest: ModuleManifest
    suspend fun onLoad(context: ModuleContext)
    suspend fun onUnload()
}

/** A module as it exists before loading: source or bytecode plus its manifest. */
data class ModuleArtifact(
    val manifest: ModuleManifest,
    val source: String? = null,
    val dexPath: String? = null,
)

class ModuleLoadFailed(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Loads and unloads modules of one tier.
 *
 * Implementations must not perform their own governance check — the caller gates
 * through [com.sorora.core.Organism.gate] first, and a host that also decided for
 * itself would make the ledger a partial record.
 */
interface ModuleHost {
    val tier: ModuleTier
    suspend fun load(artifact: ModuleArtifact, context: ModuleContext): SororaModule
    suspend fun unload(moduleId: String)
    fun loaded(): List<ModuleManifest>
}
