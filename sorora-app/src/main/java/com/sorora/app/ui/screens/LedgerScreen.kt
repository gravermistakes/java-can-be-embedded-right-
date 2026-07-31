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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.sorora.app.ui.EmptyState
import com.sorora.app.ui.SororaTheme
import com.sorora.app.ui.Strings
import com.sorora.core.Layer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LedgerRow(
    val seq: Long,
    val layer: Layer,
    val timestamp: Long,
    val summary: String,
    val hash: String,
)

data class LedgerUiState(
    val rows: List<LedgerRow> = emptyList(),
    val filter: Layer? = null,
    /** Null means intact. Non-null is the sequence where verification failed. */
    val brokenAtSeq: Long? = null,
    val brokenAtHash: String? = null,
)

class LedgerViewModel : ViewModel() {
    private val _state = MutableStateFlow(LedgerUiState(rows = FakeLedger.rows))
    val state: StateFlow<LedgerUiState> = _state.asStateFlow()

    fun setFilter(layer: Layer?) {
        _state.value = _state.value.copy(filter = layer)
    }
}

@Composable
fun LedgerScreen(viewModel: LedgerViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LedgerContent(state = state, onFilter = viewModel::setFilter)
}

@Composable
fun LedgerContent(
    state: LedgerUiState,
    onFilter: (Layer?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val visible = state.rows.filter { state.filter == null || it.layer == state.filter }

    Column(modifier = modifier.fillMaxSize()) {
        IntegrityBanner(state)
        LayerFilterRow(selected = state.filter, onSelect = onFilter)
        Box(modifier = Modifier.weight(1f)) {
            if (visible.isEmpty()) {
                EmptyState(Strings.Empty.LEDGER)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(visible, key = { it.seq }) { ChainRow(it) }
                }
            }
        }
    }
}

/**
 * A broken chain is not a warning, it is a stop condition — if the record cannot be
 * trusted, nothing the app says about its own past can be either. It gets the error
 * colour and stays pinned to the top.
 */
@Composable
private fun IntegrityBanner(state: LedgerUiState) {
    val broken = state.brokenAtHash != null
    Surface(
        color = if (broken) MaterialTheme.colorScheme.errorContainer
        else MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = if (broken) {
                Strings.Errors.CHAIN_BROKEN.format(state.brokenAtHash)
            } else {
                "${Strings.Ledger.INTACT} · ${state.rows.size} records"
            },
            style = MaterialTheme.typography.labelMedium,
            color = if (broken) MaterialTheme.colorScheme.onErrorContainer
            else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun LayerFilterRow(selected: Layer?, onSelect: (Layer?) -> Unit) {
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item {
            FilterChip(
                selected = selected == null,
                onClick = { onSelect(null) },
                label = { Text(Strings.Ledger.ALL_LAYERS) },
            )
        }
        items(Layer.entries) { layer ->
            FilterChip(
                selected = selected == layer,
                onClick = { onSelect(layer) },
                label = { Text(layer.name.lowercase().replaceFirstChar { it.uppercase() }) },
                leadingIcon = { LayerDot(layer) },
            )
        }
    }
}

@Composable
private fun ChainRow(row: LedgerRow) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LayerDot(row.layer)
        Column(modifier = Modifier.padding(start = 10.dp).weight(1f)) {
            Text(row.summary, style = MaterialTheme.typography.bodySmall)
            Text(
                "#${row.seq}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            row.hash.take(8),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private object FakeLedger {
    val rows = listOf(
        LedgerRow(0, Layer.GOVERNANCE, 0, "genesis", "0000000000000000"),
        LedgerRow(1, Layer.PERCEPTION, 0, "retrieve k=10 α=0.70", "3f9a2c11a0bb41de"),
        LedgerRow(2, Layer.COGNITION, 0, "infer (4 msgs)", "8c1d77ef2210ba03"),
        LedgerRow(3, Layer.METACOGNITION, 0, "routed to local-qwen (LOCAL) cost=0.000000", "b204ff9a7c3e1180"),
        LedgerRow(4, Layer.ACTION, 0, "github.list_workflow_runs", "5ae0913bb7cc2204"),
        LedgerRow(5, Layer.GOVERNANCE, 0, "grant net.github to triage-bot -> held for human", "cc7712aa9e0d4471"),
    )
}

@Preview
@Composable
private fun LedgerPreview() {
    SororaTheme { LedgerContent(state = LedgerUiState(rows = FakeLedger.rows), onFilter = {}) }
}
