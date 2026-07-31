package com.sorora.rag

import com.sorora.core.Layer
import com.sorora.core.Organism
import com.sorora.inference.Embedder
import com.sorora.inference.SemanticCache
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * The retriever over retrievers.
 *
 * Three steps, in order:
 *
 *  1. **Route** — decide which corpora are worth asking, using their descriptors.
 *     Asking every index is correct and slow; on a phone the difference matters.
 *  2. **Fan out** — query the survivors concurrently, semantically and structurally.
 *  3. **Fuse** — blend the two notions of relatedness at the caller's α, then
 *     combine across corpora by reciprocal rank so that no single large corpus can
 *     crowd out a small, sharply relevant one on raw score alone.
 */
class FederatedRag(
    private val embedder: Embedder,
    private val organism: Organism,
    private val wl: WeisfeilerLehman = WeisfeilerLehman(),
    /** Corpora scoring below this against the query are not queried at all. */
    private val routingFloor: Double = 0.05,
    /** The `k` in reciprocal rank fusion. Higher flattens the rank advantage. */
    private val rrfK: Int = 60,
) : RagOfRags {

    private val registry = ConcurrentHashMap<String, Corpus>()

    override fun register(corpus: Corpus) {
        registry[corpus.id] = corpus
    }

    override fun unregister(corpusId: String) {
        registry.remove(corpusId)
    }

    override fun corpora(): List<Corpus> = registry.values.sortedBy { it.id }

    override suspend fun retrieve(query: Query, k: Int): List<Hit> =
        organism.enter(Layer.PERCEPTION, "retrieve k=$k α=${"%.2f".format(query.alpha)}") {
            val embedding = query.embedding
                ?: query.text
                    .takeIf { it.isNotBlank() }
                    ?.let { embedder.embed(listOf(it)).firstOrNull() }

            val selected = route(query, embedding)
            if (selected.isEmpty()) return@enter emptyList()

            organism.witness.record(
                Layer.PERCEPTION,
                "routed to ${selected.size}/${registry.size} corpora: " +
                    selected.joinToString(",") { it.id }
            )

            val perCorpus = coroutineScope {
                selected.map { corpus ->
                    async { corpus.id to searchOne(corpus, query, embedding, k) }
                }.map { it.await() }
            }

            fuse(perCorpus, query.alpha, k)
        }

    /**
     * Which corpora could plausibly answer.
     *
     * A corpus survives if it is semantically near the query, *or* if it contains
     * the shape being asked about. The `or` is deliberate: a corpus with the right
     * topology and the wrong vocabulary is exactly the case structural retrieval
     * exists to catch, and an `and` here would silently discard it.
     */
    private suspend fun route(query: Query, embedding: FloatArray?): List<Corpus> {
        val candidates = registry.values.filter { corpus ->
            query.corpusFilter?.contains(corpus.id) ?: true
        }
        if (candidates.size <= 1) return candidates

        val shapeHash = query.shape?.let { nodeId ->
            candidates.firstNotNullOfOrNull { it.wlHashOf(nodeId) }
        }

        return candidates.filter { corpus ->
            val descriptor = corpus.descriptor()
            if (descriptor.documentCount == 0) return@filter false

            val semanticFit = if (embedding != null && descriptor.centroid != null) {
                SemanticCache.cosine(embedding, descriptor.centroid)
            } else {
                0.0
            }
            val structuralFit = if (shapeHash != null) {
                if (descriptor.shapeHistogram.containsKey(shapeHash)) 1.0 else 0.0
            } else {
                0.0
            }

            // No usable signal either way means we cannot rule the corpus out.
            if (embedding == null && shapeHash == null) return@filter true
            maxOf(semanticFit, structuralFit) >= routingFloor
        }
    }

    private suspend fun searchOne(
        corpus: Corpus,
        query: Query,
        embedding: FloatArray?,
        k: Int,
    ): List<Hit> {
        val overFetch = k * OVERFETCH
        val semantic = if (embedding != null) corpus.searchSemantic(embedding, overFetch) else emptyList()
        val isomorphic = query.shape
            ?.let { corpus.wlHashOf(it) }
            ?.let { corpus.searchIsomorphic(it, overFetch) }
            .orEmpty()
        return semantic + isomorphic
    }

    /**
     * Blend the two scores at α, then combine across corpora by reciprocal rank.
     *
     * Raw scores from different corpora are not comparable — one index's 0.8 is
     * another's 0.4 — so the cross-corpus combination uses rank, which is. The α
     * blend happens first, inside each corpus, where the scores *are* comparable.
     */
    private fun fuse(
        perCorpus: List<Pair<String, List<Hit>>>,
        alpha: Double,
        k: Int,
    ): List<Hit> {
        val fused = HashMap<String, Hit>()
        val rrf = HashMap<String, Double>()

        for ((corpusId, hits) in perCorpus) {
            val merged = HashMap<String, Hit>()
            for (hit in hits) {
                val existing = merged[hit.document.id]
                merged[hit.document.id] = if (existing == null) {
                    hit
                } else {
                    // The same document found both ways: keep the best of each score.
                    existing.copy(
                        semanticScore = maxOf(existing.semanticScore, hit.semanticScore),
                        isomorphicScore = maxOf(existing.isomorphicScore, hit.isomorphicScore),
                        kind = MatchKind.BOTH,
                    )
                }
            }

            val blended = merged.values
                .map { hit ->
                    hit.copy(
                        score = alpha * hit.semanticScore + (1.0 - alpha) * hit.isomorphicScore,
                        corpusId = corpusId,
                    )
                }
                .sortedByDescending { it.score }

            for ((rank, hit) in blended.withIndex()) {
                val key = "$corpusId/${hit.document.id}"
                fused[key] = hit
                rrf[key] = (rrf[key] ?: 0.0) + 1.0 / (rrfK + rank + 1).toDouble()
            }
        }

        return fused.entries
            .sortedByDescending { rrf[it.key] ?: 0.0 }
            .take(k)
            .map { it.value }
    }

    private companion object {
        /** Fetch this multiple of k per corpus so fusion has something to choose from. */
        const val OVERFETCH = 3
    }
}
