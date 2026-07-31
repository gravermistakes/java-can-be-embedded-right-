package com.sorora.rag

import com.sorora.core.Digests

/**
 * Structural hashing by Weisfeiler–Lehman colour refinement.
 *
 * The idea: start every node with a label describing only itself, then repeatedly
 * replace each label with a hash of (own label, sorted multiset of neighbour
 * labels). After *k* rounds a node's label is a canonical fingerprint of its *k*-hop
 * neighbourhood, so two nodes whose *k*-hop neighbourhoods are isomorphic collide by
 * construction — and retrieval by structure becomes a hash join rather than a
 * subgraph-isomorphism search.
 *
 * This is 1-WL. It is not a complete isomorphism test: there exist non-isomorphic
 * graphs it cannot separate (regular graphs are the classic family). That is an
 * acceptable trade here — we want a cheap, high-recall structural bucket that a
 * re-rank can then refine, not a decision procedure. Cost is `O(k·|E|)` to index and
 * a single indexed equality lookup to query, which is what makes it viable on a
 * phone.
 *
 * Two knobs matter:
 *  - [depth] — how far structure has to agree. Low values bucket aggressively; high
 *    values approach exact neighbourhood equality.
 *  - [includeEdgeTypes] — whether an edge's kind participates. Off, this matches
 *    pure topology; on, a call-graph motif will not collide with a reply-tree motif
 *    that happens to have the same shape.
 */
class WeisfeilerLehman(
    private val depth: Int = 3,
    private val includeEdgeTypes: Boolean = true,
    private val algorithm: String = Digests.SHA_256,
    private val hashLength: Int = 16,
) {

    /** Hashes for every node, after [depth] rounds of refinement. */
    fun hashAll(nodes: List<GraphNode>, edges: List<GraphEdge>): Map<String, String> {
        if (nodes.isEmpty()) return emptyMap()

        val adjacency = buildAdjacency(nodes, edges)
        var labels: Map<String, String> = nodes.associate { it.id to seedLabel(it) }

        repeat(depth) {
            labels = labels.mapValues { (nodeId, label) ->
                val neighbourLabels = adjacency[nodeId]
                    .orEmpty()
                    .map { (neighbourId, edgeType) ->
                        val neighbourLabel = labels[neighbourId] ?: ABSENT
                        if (includeEdgeTypes) "$edgeType:$neighbourLabel" else neighbourLabel
                    }
                    .sorted()
                digest(label, neighbourLabels)
            }
        }
        return labels
    }

    fun hashOf(nodeId: String, nodes: List<GraphNode>, edges: List<GraphEdge>): String? =
        hashAll(nodes, edges)[nodeId]

    /**
     * Similarity between two shape histograms, as the cosine of their WL-label count
     * vectors. This is the graph-kernel view: graphs are similar when they are built
     * from similar distributions of local structure.
     */
    fun histogramSimilarity(a: Map<String, Int>, b: Map<String, Int>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var dot = 0.0
        for ((hash, countA) in a) {
            val countB = b[hash] ?: continue
            dot += countA.toDouble() * countB.toDouble()
        }
        if (dot == 0.0) return 0.0
        val normA = Math.sqrt(a.values.sumOf { it.toDouble() * it.toDouble() })
        val normB = Math.sqrt(b.values.sumOf { it.toDouble() * it.toDouble() })
        return dot / (normA * normB)
    }

    /**
     * Graded structural agreement between two nodes: the fraction of refinement
     * rounds whose labels still match.
     *
     * A plain hash comparison is all-or-nothing at [depth]; this degrades, so two
     * nodes that agree locally but diverge further out score above zero rather than
     * dropping out entirely. Used to re-rank inside an isomorphic bucket.
     */
    fun gradedSimilarity(
        nodeA: String,
        nodeB: String,
        nodes: List<GraphNode>,
        edges: List<GraphEdge>,
    ): Double {
        val adjacency = buildAdjacency(nodes, edges)
        var labels: Map<String, String> = nodes.associate { it.id to seedLabel(it) }
        if (nodeA !in labels || nodeB !in labels) return 0.0

        var agreements = if (labels[nodeA] == labels[nodeB]) 1 else 0
        repeat(depth) {
            labels = labels.mapValues { (nodeId, label) ->
                val neighbourLabels = adjacency[nodeId]
                    .orEmpty()
                    .map { (neighbourId, edgeType) ->
                        val neighbourLabel = labels[neighbourId] ?: ABSENT
                        if (includeEdgeTypes) "$edgeType:$neighbourLabel" else neighbourLabel
                    }
                    .sorted()
                digest(label, neighbourLabels)
            }
            if (labels[nodeA] == labels[nodeB]) agreements++
        }
        return agreements.toDouble() / (depth + 1).toDouble()
    }

    /**
     * The seed label describes a node without reference to its neighbours. Type and
     * degree only — deliberately *not* the node's text, so that structural matching
     * stays independent of semantic matching rather than quietly duplicating it.
     */
    private fun seedLabel(node: GraphNode): String = node.type

    /** Undirected adjacency: structural similarity should not depend on edge direction. */
    private fun buildAdjacency(
        nodes: List<GraphNode>,
        edges: List<GraphEdge>,
    ): Map<String, List<Pair<String, String>>> {
        val known = nodes.mapTo(HashSet()) { it.id }
        val adjacency = HashMap<String, MutableList<Pair<String, String>>>(nodes.size)
        for (node in nodes) adjacency[node.id] = ArrayList()
        for (edge in edges) {
            if (edge.from !in known || edge.to !in known) continue
            adjacency[edge.from]?.add(edge.to to edge.type)
            adjacency[edge.to]?.add(edge.from to edge.type)
        }
        return adjacency
    }

    private fun digest(own: String, neighbours: List<String>): String =
        Digests.hex(
            algorithm,
            own.toByteArray(),
            SEPARATOR,
            neighbours.joinToString(",").toByteArray(),
        ).take(hashLength)

    private companion object {
        val SEPARATOR = byteArrayOf(0x1F)
        const val ABSENT = "?"
    }
}
