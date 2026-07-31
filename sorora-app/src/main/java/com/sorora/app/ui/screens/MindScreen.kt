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
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.sorora.app.ui.EmptyState
import com.sorora.app.ui.SororaTheme
import com.sorora.app.ui.Strings
import com.sorora.rag.MatchKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CorpusRow(val id: String, val displayName: String, val documentCount: Int)

data class ResultRow(
    val documentId: String,
    val corpusId: String,
    val snippet: String,
    val score: Double,
    val kind: MatchKind,
)

data class MindUiState(
    val corpora: List<CorpusRow> = emptyList(),
    val results: List<ResultRow> = emptyList(),
    val alpha: Float = 0.7f,
    val query: String = "",
    val searching: Boolean = false,
    /** Corpora that failed this query. Other results are still valid. */
    val failedCorpora: List<String> = emptyList(),
)

class MindViewModel : ViewModel() {
    private val _state = MutableStateFlow(
        MindUiState(corpora = FakeMind.corpora, results = FakeMind.results)
    )
    val state: StateFlow<MindUiState> = _state.asStateFlow()

    fun setAlpha(alpha: Float) {
        _state.value = _state.value.copy(alpha = alpha)
        // Seam: re-rank live against the existing hit set — this is a blend of scores
        // already computed, not a new retrieval, so it should not hit the network.
    }

    fun setQuery(query: String) {
        _state.value = _state.value.copy(query = query)
    }

    fun search() {
        // Seam: FederatedRag.retrieve(Query(text, alpha = state.alpha), k)
    }
}

@Composable
fun MindScreen(viewModel: MindViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    MindContent(
        state = state,
        onQueryChange = viewModel::setQuery,
        onAlphaChange = viewModel::setAlpha,
        onSearch = viewModel::search,
    )
}

@Composable
fun MindContent(
    state: MindUiState,
    onQueryChange: (String) -> Unit,
    onAlphaChange: (Float) -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize().padding(12.dp)) {
        OutlinedTextField(
            value = state.query,
            onValueChange = onQueryChange,
            placeholder = { Text(Strings.Mind.QUERY_HINT) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        BlendSlider(alpha = state.alpha, onAlphaChange = onAlphaChange)

        CorpusStrip(state.corpora)

        state.failedCorpora.forEach { corpus ->
            Text(
                Strings.Errors.CORPUS_FAILED.format(corpus),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Box(modifier = Modifier.weight(1f)) {
            when {
                state.corpora.isEmpty() -> EmptyState(Strings.Empty.MIND)
                else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.results, key = { it.corpusId + it.documentId }) { ResultCard(it) }
                }
            }
        }
    }
}

/**
 * The semantic ⇄ isomorphic control.
 *
 * Labelled in plain language at the ends because "isomorphic" is not a word a user
 * should need in order to use the app: sliding left asks for things built the same
 * way, sliding right asks for things that mean the same. Moving it re-ranks what is
 * already on screen rather than issuing a new query, so it behaves like a mixing
 * desk fader — continuous, reversible, and free.
 */
@Composable
private fun BlendSlider(alpha: Float, onAlphaChange: (Float) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(Strings.Mind.BLEND_STRUCTURAL, style = MaterialTheme.typography.labelSmall)
            Text(Strings.Mind.BLEND_SEMANTIC, style = MaterialTheme.typography.labelSmall)
        }
        Slider(value = alpha, onValueChange = onAlphaChange, valueRange = 0f..1f)
    }
}

@Composable
private fun CorpusStrip(corpora: List<CorpusRow>) {
    if (corpora.isEmpty()) return
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        corpora.take(MAX_VISIBLE_CORPORA).forEach { corpus ->
            AssistChip(
                onClick = {},
                label = { Text("${corpus.displayName} · ${corpus.documentCount}") },
            )
        }
        if (corpora.size > MAX_VISIBLE_CORPORA) {
            Text(
                "+${corpora.size - MAX_VISIBLE_CORPORA}",
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        }
    }
}

@Composable
private fun ResultCard(result: ResultRow) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(result.corpusId, style = MaterialTheme.typography.labelMedium)
                AssistChip(
                    onClick = {},
                    label = { Text(result.kind.tag()) },
                    colors = AssistChipDefaults.assistChipColors(),
                )
            }
            Text(
                result.snippet,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(top = 6.dp),
            )
            Text(
                "%.3f".format(result.score),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun MatchKind.tag(): String = when (this) {
    MatchKind.SEMANTIC -> Strings.Mind.TAG_SEMANTIC
    MatchKind.ISOMORPHIC -> Strings.Mind.TAG_ISOMORPHIC
    MatchKind.BOTH -> Strings.Mind.TAG_BOTH
}

private const val MAX_VISIBLE_CORPORA = 4

private object FakeMind {
    val corpora = listOf(
        CorpusRow("repo:gapage", "gapage", 214),
        CorpusRow("repo:harness", "agent-harness-generator", 1877),
        CorpusRow("matrix:#sorora", "#sorora", 4310),
        CorpusRow("witness", "witness chain", 902),
    )
    val results = listOf(
        ResultRow(
            "d1", "repo:gapage",
            "governance/report_generator.pl — append-only ledger write",
            0.91, MatchKind.BOTH,
        ),
        ResultRow(
            "d2", "repo:harness",
            "packages/core/src/witness.ts — same hash-chain motif, different vocabulary",
            0.78, MatchKind.ISOMORPHIC,
        ),
        ResultRow(
            "d3", "matrix:#sorora",
            "\"the ledger has to survive the process dying\"",
            0.74, MatchKind.SEMANTIC,
        ),
    )
}

@Preview
@Composable
private fun MindPreview() {
    SororaTheme {
        MindContent(
            state = MindUiState(corpora = FakeMind.corpora, results = FakeMind.results),
            onQueryChange = {},
            onAlphaChange = {},
            onSearch = {},
        )
    }
}
