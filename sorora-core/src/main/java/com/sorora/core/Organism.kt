package com.sorora.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Something governance was asked to allow. */
sealed interface Proposal {
    val summary: String

    /** A module wants a capability it does not currently hold. */
    data class GrantCapability(
        val moduleId: String,
        val capability: Capability,
        val scope: String,
        override val summary: String = "grant ${capability.id} to $moduleId",
    ) : Proposal

    /** A hot-loadable sandboxed module. Cheap to allow, cheap to roll back. */
    data class LoadSoftModule(
        val moduleId: String,
        val sourceHash: String,
        val newCapabilities: Set<Capability>,
        override val summary: String = "load soft module $moduleId",
    ) : Proposal

    /** Compiled bytecode with full platform access. Never auto-approved. */
    data class LoadHardModule(
        val moduleId: String,
        val dexHash: String,
        override val summary: String = "load hard module $moduleId",
    ) : Proposal

    /** The agent rewriting its own source. */
    data class SelfModify(
        val targetPath: String,
        val diffHash: String,
        override val summary: String = "self-modify $targetPath",
    ) : Proposal
}

sealed interface Decision {
    data class Approve(val reason: String) : Decision
    data class Deny(val reason: String) : Decision

    /** Held pending an explicit human answer. [prompt] is what the human is asked. */
    data class RequireHuman(val prompt: String) : Decision
}

/**
 * The gate in front of every irreversible or privilege-expanding act.
 *
 * The default policy is deliberately conservative: the only thing that passes
 * without a human is a sandboxed module that asks for nothing new.
 */
fun interface GovernancePolicy {
    fun evaluate(proposal: Proposal): Decision

    companion object {
        val Default = GovernancePolicy { proposal ->
            when (proposal) {
                is Proposal.LoadSoftModule ->
                    if (proposal.newCapabilities.isEmpty()) {
                        Decision.Approve("sandboxed, no new capabilities")
                    } else {
                        Decision.RequireHuman(
                            "Module ${proposal.moduleId} is asking for: " +
                                proposal.newCapabilities.joinToString { it.id }
                        )
                    }

                is Proposal.GrantCapability ->
                    if (proposal.capability == Capability.SELF_MODIFY) {
                        Decision.RequireHuman(
                            "${proposal.moduleId} wants permission to change the app itself."
                        )
                    } else {
                        Decision.RequireHuman(
                            "${proposal.moduleId} wants ${proposal.capability.id} " +
                                "scoped to '${proposal.scope}'."
                        )
                    }

                is Proposal.LoadHardModule ->
                    Decision.RequireHuman(
                        "Compiled module ${proposal.moduleId} runs with full app privileges."
                    )

                is Proposal.SelfModify ->
                    Decision.RequireHuman("The agent wants to rewrite ${proposal.targetPath}.")
            }
        }
    }
}

/** A transition between layers, emitted on the organism's bus. */
data class Transition(
    val from: Layer?,
    val to: Layer,
    val summary: String,
    val hash: String,
    val timestamp: Long,
)

/**
 * The cybernetic loop.
 *
 * Every phase entered through [enter] is witnessed before its body runs, so the
 * record exists even if the body throws. Governance decisions are witnessed
 * separately and always — including denials, which are the ones worth auditing.
 */
class Organism(
    val witness: Witness,
    private val policy: GovernancePolicy = GovernancePolicy.Default,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _transitions = MutableSharedFlow<Transition>(replay = 64, extraBufferCapacity = 256)
    val transitions: SharedFlow<Transition> = _transitions.asSharedFlow()

    @Volatile
    private var current: Layer? = null

    /** Runs [body] as a witnessed phase of the cycle. */
    suspend fun <T> enter(layer: Layer, summary: String, body: suspend () -> T): T {
        val previous = current
        val hash = witness.record(layer, summary)
        current = layer
        _transitions.emit(Transition(previous, layer, summary, hash, clock()))
        try {
            return body()
        } finally {
            current = previous
        }
    }

    /**
     * Puts [proposal] through the governance gate. A [Decision.RequireHuman] is not
     * an approval and not a denial — the caller must surface it and wait.
     */
    suspend fun gate(proposal: Proposal): Decision = enter(Layer.GOVERNANCE, proposal.summary) {
        val decision = policy.evaluate(proposal)
        val verdict = when (decision) {
            is Decision.Approve -> "approved: ${decision.reason}"
            is Decision.Deny -> "denied: ${decision.reason}"
            is Decision.RequireHuman -> "held for human"
        }
        witness.record(Layer.GOVERNANCE, "${proposal.summary} -> $verdict")
        decision
    }
}
