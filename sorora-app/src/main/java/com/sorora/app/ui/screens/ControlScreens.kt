package com.sorora.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.sorora.app.ui.EmptyState
import com.sorora.app.ui.SororaTheme
import com.sorora.app.ui.Strings
import com.sorora.modules.ModuleTier

// ---------------------------------------------------------------- Terminal

/**
 * The terminal surface.
 *
 * This is Termux's `TerminalView` hosted through `AndroidView` rather than a
 * reimplementation — the whole point of building on this substrate is that the
 * terminal is already correct. Wiring it needs a live `TerminalSession` from
 * `TermuxService`, which is a service binding rather than a UI concern, so the
 * interop seam is here and the binding lands with the service integration.
 */
@Composable
fun TerminalScreen(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize()) {
        EmptyState(Strings.Empty.TERMINAL)
    }
}

// ---------------------------------------------------------------- Forge

data class ModuleRow(
    val id: String,
    val displayName: String,
    val version: String,
    val tier: ModuleTier,
    val capabilities: List<String>,
    val enabled: Boolean,
    val awaitingApproval: Boolean = false,
)

@Composable
fun ForgeScreen(modules: List<ModuleRow> = FakeControl.modules, modifier: Modifier = Modifier) {
    var rollbackTarget by remember { mutableStateOf<ModuleRow?>(null) }

    Column(modifier = modifier.fillMaxSize().padding(12.dp)) {
        if (modules.isEmpty()) {
            EmptyState(Strings.Empty.FORGE)
            return
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(modules, key = { it.id }) { module ->
                ModuleCard(module = module, onRollback = { rollbackTarget = module })
            }
        }
    }

    rollbackTarget?.let { target ->
        ConfirmDialog(
            title = Strings.Confirm.ROLLBACK_TITLE.format(target.displayName),
            body = Strings.Confirm.ROLLBACK_BODY.format(target.version),
            confirmLabel = Strings.Confirm.ROLLBACK_YES,
            dismissLabel = Strings.Confirm.ROLLBACK_NO,
            onConfirm = { rollbackTarget = null },
            onDismiss = { rollbackTarget = null },
        )
    }
}

@Composable
private fun ModuleCard(module: ModuleRow, onRollback: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(module.displayName, style = MaterialTheme.typography.titleSmall)
                    Text(
                        "${module.version} · ${module.tier.label()}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = module.enabled, onCheckedChange = {})
            }

            if (module.capabilities.isNotEmpty()) {
                Row(
                    modifier = Modifier.padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    module.capabilities.forEach { capability ->
                        AssistChip(onClick = {}, label = { Text(capability) })
                    }
                }
            }

            if (module.awaitingApproval) {
                Text(
                    Strings.Errors.AWAITING_APPROVAL,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            Row(modifier = Modifier.padding(top = 8.dp)) {
                Button(onClick = {}) { Text(Strings.Forge.COMPILE_AND_LOAD) }
                TextButton(onClick = onRollback) { Text(Strings.Confirm.ROLLBACK_YES) }
            }
        }
    }
}

private fun ModuleTier.label(): String = when (this) {
    ModuleTier.SOFT -> Strings.Forge.TIER_SOFT
    ModuleTier.HARD -> Strings.Forge.TIER_HARD
}

// ---------------------------------------------------------------- Vault

data class SecretRow(
    val key: String,
    val provider: String,
    val createdAt: String,
    val holders: List<String>,
)

/** Renders metadata only. There is deliberately no code path here that reads a value. */
@Composable
fun VaultScreen(secrets: List<SecretRow> = FakeControl.secrets, modifier: Modifier = Modifier) {
    var revokeTarget by remember { mutableStateOf<Pair<SecretRow, String>?>(null) }

    Column(modifier = modifier.fillMaxSize().padding(12.dp)) {
        if (secrets.isEmpty()) {
            EmptyState(Strings.Empty.VAULT)
            return
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(secrets, key = { it.key }) { secret ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            secret.key,
                            style = MaterialTheme.typography.titleSmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            "${secret.provider} · ${secret.createdAt}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        secret.holders.forEach { holder ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(holder, style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { revokeTarget = secret to holder }) {
                                    Text(Strings.Confirm.REVOKE_YES)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    revokeTarget?.let { (secret, holder) ->
        ConfirmDialog(
            title = Strings.Confirm.REVOKE_TITLE,
            body = Strings.Confirm.REVOKE_BODY.format(holder, secret.key),
            confirmLabel = Strings.Confirm.REVOKE_YES,
            dismissLabel = Strings.Confirm.REVOKE_NO,
            onConfirm = { revokeTarget = null },
            onDismiss = { revokeTarget = null },
        )
    }
}

// ---------------------------------------------------------------- Nets

data class IntegrationRow(
    val id: String,
    val displayName: String,
    val connected: Boolean,
    val account: String?,
    val detail: String,
)

@Composable
fun NetsScreen(
    integrations: List<IntegrationRow> = FakeControl.integrations,
    modifier: Modifier = Modifier,
) {
    var disconnectTarget by remember { mutableStateOf<IntegrationRow?>(null) }

    Column(modifier = modifier.fillMaxSize().padding(12.dp)) {
        if (integrations.isEmpty()) {
            EmptyState(Strings.Empty.NETS)
            return
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(integrations, key = { it.id }) { integration ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(
                                integration.displayName,
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                integration.account ?: integration.detail,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (integration.connected) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                            )
                        }
                        TextButton(onClick = { disconnectTarget = integration }) {
                            Text(
                                if (integration.connected) {
                                    Strings.Confirm.DISCONNECT_YES
                                } else {
                                    "Connect"
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    disconnectTarget?.let { target ->
        ConfirmDialog(
            title = Strings.Confirm.DISCONNECT_TITLE.format(target.displayName),
            body = Strings.Confirm.DISCONNECT_BODY.format(target.displayName),
            confirmLabel = Strings.Confirm.DISCONNECT_YES,
            dismissLabel = Strings.Confirm.DISCONNECT_NO,
            onConfirm = { disconnectTarget = null },
            onDismiss = { disconnectTarget = null },
        )
    }
}

// ---------------------------------------------------------------- Bot Lab

data class SlashCommandDraft(
    val name: String = "",
    val description: String = "",
    val guildScoped: Boolean = true,
)

@Composable
fun BotLabScreen(
    applications: List<String> = FakeControl.applications,
    modifier: Modifier = Modifier,
) {
    var draft by remember { mutableStateOf(SlashCommandDraft()) }

    Column(modifier = modifier.fillMaxSize().padding(12.dp)) {
        if (applications.isEmpty()) {
            EmptyState(Strings.Empty.BOT_LAB)
            return
        }

        Text(applications.first(), style = MaterialTheme.typography.titleMedium)

        OutlinedTextField(
            value = draft.name,
            onValueChange = { draft = draft.copy(name = it) },
            label = { Text("Command name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )
        OutlinedTextField(
            value = draft.description,
            onValueChange = { draft = draft.copy(description = it) },
            label = { Text("Description") },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                if (draft.guildScoped) "Guild command" else "Global command",
                style = MaterialTheme.typography.bodyMedium,
            )
            Switch(
                checked = draft.guildScoped,
                onCheckedChange = { draft = draft.copy(guildScoped = it) },
            )
        }
        Button(
            onClick = {},
            enabled = draft.name.isNotBlank(),
            modifier = Modifier.padding(top = 12.dp),
        ) {
            Text("Deploy")
        }
    }
}

// ---------------------------------------------------------------- Shared

@Composable
private fun ConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    dismissLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel) } },
    )
}

private object FakeControl {
    val modules = listOf(
        ModuleRow(
            "triage-bot", "CI triage", "0.3.1", ModuleTier.SOFT,
            listOf("net.github"), enabled = true,
        ),
        ModuleRow(
            "indexer", "Repo indexer", "1.0.0", ModuleTier.HARD,
            listOf("fs.read", "rag.write"), enabled = true, awaitingApproval = true,
        ),
    )
    val secrets = listOf(
        SecretRow("github.pat", "GitHub", "2026-07-14", listOf("triage-bot")),
        SecretRow("matrix.token", "Matrix", "2026-07-02", emptyList()),
    )
    val integrations = listOf(
        IntegrationRow("github", "GitHub", true, "gravermistakes", "connected"),
        IntegrationRow("gitlab", "GitLab", false, null, "not connected"),
        IntegrationRow("discord", "Discord", true, "sorora#0001", "connected"),
        IntegrationRow("reddit", "Reddit", false, null, "not connected"),
        IntegrationRow("matrix", "Matrix", true, "@anja:matrix.org", "connected"),
    )
    val applications = listOf("Sorora Mechanica (bot)")
}

@Preview
@Composable
private fun ForgePreview() {
    SororaTheme { ForgeScreen() }
}

@Preview
@Composable
private fun VaultPreview() {
    SororaTheme { VaultScreen() }
}
