package com.sorora.rag

/** A node in a corpus's property graph. */
data class GraphNode(
    val id: String,
    val type: String,
    val label: String,
    val properties: Map<String, String> = emptyMap(),
)

data class GraphEdge(
    val from: String,
    val to: String,
    val type: String,
)

/**
 * A retrievable unit, carrying both of the things retrieval can key on: the text
 * that gives it meaning and the node that gives it shape.
 */
data class Document(
    val id: String,
    val text: String,
    val nodeId: String? = null,
    val metadata: Map<String, String> = emptyMap(),
)

/**
 * A query may be semantic, structural, or both.
 *
 * [shape] names a node whose *structure* the caller wants matched — "find me things
 * shaped like this one" — as opposed to [text], which asks for things that mean the
 * same. The two are independent and routinely disagree, which is the point.
 */
data class Query(
    val text: String = "",
    val embedding: FloatArray? = null,
    val shape: String? = null,
    /** 1.0 is purely semantic, 0.0 purely structural. Surfaced as a slider. */
    val alpha: Double = 0.7,
    val corpusFilter: Set<String>? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is Query &&
                text == other.text &&
                shape == other.shape &&
                alpha == other.alpha &&
                corpusFilter == other.corpusFilter &&
                (embedding?.contentEquals(other.embedding) ?: (other.embedding == null)))

    override fun hashCode(): Int {
        var result = text.hashCode()
        result = 31 * result + (embedding?.contentHashCode() ?: 0)
        result = 31 * result + (shape?.hashCode() ?: 0)
        result = 31 * result + alpha.hashCode()
        result = 31 * result + (corpusFilter?.hashCode() ?: 0)
        return result
    }
}

/** Why a hit was returned, kept so the UI can tag each result honestly. */
enum class MatchKind { SEMANTIC, ISOMORPHIC, BOTH }

data class Hit(
    val document: Document,
    val corpusId: String,
    val score: Double,
    val semanticScore: Double,
    val isomorphicScore: Double,
    val kind: MatchKind,
)

/**
 * One index. Every source is its own corpus — each repo, each guild, each room, each
 * subreddit, the terminal scrollback, the module tree, the witness chain.
 */
interface Corpus {
    val id: String
    val displayName: String

    suspend fun size(): Int
    suspend fun add(documents: List<Document>, nodes: List<GraphNode>, edges: List<GraphEdge>)

    suspend fun searchSemantic(embedding: FloatArray, k: Int): List<Hit>
    suspend fun searchIsomorphic(wlHash: String, k: Int): List<Hit>

    /** Structural hash of [nodeId] at the corpus's configured depth, if it has one. */
    suspend fun wlHashOf(nodeId: String): String?

    /** Cheap summary used to decide whether this corpus is worth querying at all. */
    suspend fun descriptor(): CorpusDescriptor
}

/**
 * A corpus's fingerprint: where it sits in embedding space, and what shapes it
 * contains. Routing uses this to skip corpora that cannot plausibly answer — a
 * topology question should not scan a corpus of flat prose.
 */
data class CorpusDescriptor(
    val corpusId: String,
    val documentCount: Int,
    val centroid: FloatArray?,
    /** WL hash -> occurrence count, truncated to the most common shapes. */
    val shapeHistogram: Map<String, Int>,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is CorpusDescriptor &&
                corpusId == other.corpusId &&
                documentCount == other.documentCount &&
                shapeHistogram == other.shapeHistogram &&
                (centroid?.contentEquals(other.centroid) ?: (other.centroid == null)))

    override fun hashCode(): Int {
        var result = corpusId.hashCode()
        result = 31 * result + documentCount
        result = 31 * result + (centroid?.contentHashCode() ?: 0)
        result = 31 * result + shapeHistogram.hashCode()
        return result
    }
}

/** Retrieval over retrievers. */
interface RagOfRags {
    fun register(corpus: Corpus)
    fun unregister(corpusId: String)
    fun corpora(): List<Corpus>
    suspend fun retrieve(query: Query, k: Int = 10): List<Hit>
}
