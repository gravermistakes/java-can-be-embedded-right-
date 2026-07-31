package com.sorora.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.sorora.app.ui.EmptyState
import com.sorora.app.ui.LocalLayerColors
import com.sorora.app.ui.SororaTheme
import com.sorora.app.ui.Strings
import com.sorora.core.Layer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A row in the conversation. Tool calls and witness events are peers of messages. */
sealed interface ConsoleEntry {
    val id: String

    data class UserTurn(override val id: String, val text: String) : ConsoleEntry

    data class AgentTurn(
        override val id: String,
        val text: String,
        /** Collapsed by default; the summary is always visible even when collapsed. */
        val reasoningSummary: String?,
        val reasoning: String?,
        val providerId: String,
        val costUsd: Double,
    ) : ConsoleEntry

    data class ToolCall(
        override val id: String,
        val name: String,
        val argumentsPreview: String,
        val result: String?,
        val failed: Boolean = false,
    ) : ConsoleEntry

    data class WitnessEvent(
        override val id: String,
        val layer: Layer,
        val summary: String,
        val hash: String,
    ) : ConsoleEntry
}

data class ConsoleUiState(
    val entries: List<ConsoleEntry> = emptyList(),
    val streaming: Boolean = false,
    val error: String? = null,
)

class ConsoleViewModel : ViewModel() {
    private val _state = MutableStateFlow(ConsoleUiState(entries = FakeConsole.entries))
    val state: StateFlow<ConsoleUiState> = _state.asStateFlow()

    fun send(text: String) {
        if (text.isBlank()) return
        _state.value = _state.value.copy(
            entries = _state.value.entries +
                ConsoleEntry.UserTurn(id = "u${System.nanoTime()}", text = text),
            streaming = true,
        )
        // Seam: the real implementation hands this to LadderRouter through the agent
        // loop and appends entries as the organism emits transitions.
    }
}

@Composable
fun ConsoleScreen(viewModel: ConsoleViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    ConsoleContent(state = state, onSend = viewModel::send)
}

@Composable
fun ConsoleContent(
    state: ConsoleUiState,
    onSend: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f)) {
            if (state.entries.isEmpty()) {
                EmptyState(Strings.Empty.CONSOLE)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp),
                ) {
                    items(state.entries, key = { it.id }) { entry -> EntryRow(entry) }
                }
            }
        }
        if (state.streaming) StreamingIndicator()
        state.error?.let { ErrorBar(it) }
        Composer(onSend = onSend)
    }
}

@Composable
private fun EntryRow(entry: ConsoleEntry) {
    when (entry) {
        is ConsoleEntry.UserTurn -> UserRow(entry)
        is ConsoleEntry.AgentTurn -> AgentRow(entry)
        is ConsoleEntry.ToolCall -> ToolCallRow(entry)
        is ConsoleEntry.WitnessEvent -> WitnessRow(entry)
    }
}

@Composable
private fun UserRow(entry: ConsoleEntry.UserTurn) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(0.85f),
        ) {
            Text(entry.text, modifier = Modifier.padding(12.dp))
        }
    }
}

@Composable
private fun AgentRow(entry: ConsoleEntry.AgentTurn) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        if (entry.reasoningSummary != null) {
            // Never auto-expands, not even on failure — the summary is the contract,
            // the full trace is opt-in.
            Row(
                modifier = Modifier
                    .clickable { expanded = !expanded }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LayerDot(Layer.COGNITION)
                Text(
                    entry.reasoningSummary,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                ) {
                    Text(
                        entry.reasoning.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        }
        Text(entry.text, style = MaterialTheme.typography.bodyMedium)
        Text(
            "${entry.providerId} · ${"%.5f".format(entry.costUsd)} USD",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ToolCallRow(entry: ConsoleEntry.ToolCall) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            LayerDot(Layer.ACTION)
            Column(modifier = Modifier.padding(start = 8.dp)) {
                Text(
                    entry.name,
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = FontFamily.Monospace,
                    color = if (entry.failed) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    entry.result ?: entry.argumentsPreview,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun WitnessRow(entry: ConsoleEntry.WitnessEvent) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        LayerDot(entry.layer)
        Text(
            entry.summary,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp).weight(1f),
        )
        Text(
            entry.hash.take(8),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun LayerDot(layer: Layer, size: Int = 8) {
    Box(
        modifier = Modifier
            .size(size.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(LocalLayerColors.current.forLayer(layer))
    )
}

@Composable
private fun StreamingIndicator() {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
        Text(
            Strings.Console.THINKING,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@Composable
private fun ErrorBar(message: String) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun Composer(onSend: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    Row(
        modifier = Modifier.fillMaxWidth().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = { Text(Strings.Console.INPUT_HINT) },
            modifier = Modifier.weight(1f),
            maxLines = 4,
        )
        Box(modifier = Modifier.width(4.dp))
        IconButton(
            onClick = { onSend(text); text = "" },
            enabled = text.isNotBlank(),
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
        }
    }
}

private object FakeConsole {
    val entries: List<ConsoleEntry> = listOf(
        ConsoleEntry.UserTurn("u1", "Which of my repos have failing CI right now?"),
        ConsoleEntry.WitnessEvent("w1", Layer.PERCEPTION, "retrieve k=10 α=0.70", "3f9a2c11"),
        ConsoleEntry.ToolCall(
            "t1",
            "github.list_workflow_runs",
            """{"status":"failure"}""",
            "2 failing across 4 repos",
        ),
        ConsoleEntry.AgentTurn(
            id = "a1",
            text = "Two are red: agent-harness-generator (vitest, 3 cases) and gapage " +
                "(the Ada build can't find sledge.gpr).",
            reasoningSummary = "Checked 4 repos, 2 failing",
            reasoning = "listed repos -> filtered to those with workflows -> queried runs\n" +
                "agent-harness-generator: vitest exit 1\ngapage: gprbuild missing sledge.gpr",
            providerId = "local-qwen",
            costUsd = 0.0,
        ),
    )
}

@Preview
@Composable
private fun ConsolePreview() {
    SororaTheme {
        ConsoleContent(state = ConsoleUiState(entries = FakeConsole.entries), onSend = {})
    }
}
