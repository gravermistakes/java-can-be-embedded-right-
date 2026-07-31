package com.sorora.app.ui

/**
 * User-facing copy, collected rather than scattered.
 *
 * Voice: precise, a little severe. No exclamation marks, no apologising, no "Oops".
 * The app is a console for a system that can rewrite itself — it should read like it
 * knows that.
 *
 * These will move to string resources when localisation matters; keeping them here
 * for now makes the whole vocabulary reviewable in one place.
 */
object Strings {

    object Tabs {
        const val CONSOLE = "Console"
        const val TERMINAL = "Terminal"
        const val MIND = "Mind"
        const val LEDGER = "Ledger"
        const val CONTROL = "Control"
    }

    object Hub {
        const val FORGE = "Forge"
        const val VAULT = "Vault"
        const val NETS = "Nets"
        const val BOT_LAB = "Bot Lab"

        const val FORGE_SUBTITLE = "Modules and self-modification"
        const val VAULT_SUBTITLE = "Secrets and capability grants"
        const val NETS_SUBTITLE = "Platform integrations"
        const val BOT_LAB_SUBTITLE = "Discord application console"
    }

    object Empty {
        const val CONSOLE = "No conversation yet. Say what you need."
        const val TERMINAL = "No sessions running. Start one."
        const val FORGE = "No modules installed. The agent hasn't extended itself yet."
        const val VAULT = "No secrets stored. Nothing to leak."
        const val NETS = "No integrations connected."
        const val BOT_LAB = "No application selected. Pick one to configure its commands."
        const val MIND = "No corpora indexed. There's nothing to ask yet."
        const val LEDGER = "The chain is empty. Nothing has run yet."
    }

    object Confirm {
        const val REVOKE_TITLE = "Revoke this grant?"
        const val REVOKE_BODY =
            "%1\$s loses access to %2\$s immediately. This can't be undone from here."
        const val REVOKE_YES = "Revoke"
        const val REVOKE_NO = "Keep grant"

        const val ROLLBACK_TITLE = "Roll back %1\$s?"
        const val ROLLBACK_BODY =
            "The running version reverts to %1\$s. The current version stays in history " +
                "but stops executing."
        const val ROLLBACK_YES = "Roll back"
        const val ROLLBACK_NO = "Keep current version"

        const val DISCONNECT_TITLE = "Disconnect %1\$s?"
        const val DISCONNECT_BODY =
            "Tools and context from %1\$s stop working until you reconnect."
        const val DISCONNECT_YES = "Disconnect"
        const val DISCONNECT_NO = "Stay connected"
    }

    object Errors {
        const val TURN_FAILED = "This turn failed. %1\$s"
        const val TURN_INTERRUPTED = "This response was interrupted before it finished."
        const val SESSION_ENDED = "Session ended (%1\$s). Restart it or keep the scrollback."
        const val COMPILE_FAILED = "Compile failed at %1\$s. The previous version is still running."
        const val AWAITING_APPROVAL =
            "This module needs a capability grant before it loads. Waiting on Governance."
        const val KEYSTORE_UNAVAILABLE =
            "Secure storage is unavailable. No grant can be verified until this resolves."
        const val AUTH_EXPIRED = "%1\$s disconnected. Reconnect to restore this integration."
        const val DEGRADED =
            "%1\$s is responding slowly. Health checks are failing intermittently."
        const val DEPLOY_REJECTED = "Discord rejected %1\$s: %2\$s."
        const val CORPUS_FAILED = "%1\$s didn't respond. Other results are unaffected."
        const val CHAIN_BROKEN =
            "Chain integrity check failed at %1\$s. Stop trusting this record until this " +
                "is resolved."
    }

    object Mind {
        const val QUERY_HINT = "Ask across every corpus"
        const val BLEND_LABEL = "Matching"
        /** The slider ends, in language that does not require reading the spec. */
        const val BLEND_STRUCTURAL = "Same shape"
        const val BLEND_SEMANTIC = "Same meaning"
        const val TAG_SEMANTIC = "meaning"
        const val TAG_ISOMORPHIC = "shape"
        const val TAG_BOTH = "both"
    }

    object Console {
        const val INPUT_HINT = "Say what you need"
        const val TRACE_SHOW = "Show reasoning"
        const val TRACE_HIDE = "Hide reasoning"
        const val THINKING = "Thinking"
    }

    object Ledger {
        const val INTACT = "Chain intact"
        const val ALL_LAYERS = "All"
    }

    object Forge {
        const val COMPILE_AND_LOAD = "Compile and hot-load"
        const val TIER_SOFT = "soft"
        const val TIER_HARD = "hard"
    }
}
