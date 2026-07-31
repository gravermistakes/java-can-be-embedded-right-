package com.sorora.core

import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One link in the witness chain.
 *
 * @param prevHash hash of the preceding record; the genesis record uses [GENESIS].
 * @param payloadHash hash of the payload rather than the payload itself, so the
 *   chain stays small and can be retained when the payload cannot be.
 */
data class WitnessRecord(
    val seq: Long,
    val layer: Layer,
    val timestamp: Long,
    val summary: String,
    val payloadHash: String,
    val prevHash: String,
    val hash: String,
) {
    companion object {
        const val GENESIS: String = "0".repeat(64)
    }
}

/**
 * Append-only, tamper-evident record of every layer transition.
 *
 * This is what makes self-modification safe to permit: every proposal, grant,
 * compile and load is on the record, and the record cannot be quietly rewritten.
 * Derived from KEEL in ANALGAPES.
 */
interface Witness {
    /** Appends a record and returns its hash. */
    fun record(layer: Layer, summary: String, payload: ByteArray = ByteArray(0)): String

    fun head(): String
    fun size(): Long
    fun read(fromSeq: Long = 0, limit: Int = 100): List<WitnessRecord>

    /**
     * Recomputes every link. Returns null when the chain is intact, or the sequence
     * number of the first record whose hash does not follow from its predecessor.
     */
    fun verify(): Long?
}

/**
 * Digest selection. SHA-256 is the floor because it is present from API 21;
 * SHA3-256 is preferred where the platform provides it (API 26+).
 */
object Digests {
    const val SHA_256 = "SHA-256"
    const val SHA3_256 = "SHA3-256"

    /** The strongest digest actually available on this device. */
    fun best(): String = try {
        MessageDigest.getInstance(SHA3_256)
        SHA3_256
    } catch (_: Exception) {
        SHA_256
    }

    fun hex(algorithm: String, vararg parts: ByteArray): String {
        val md = MessageDigest.getInstance(algorithm)
        for (p in parts) md.update(p)
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * A [Witness] backed by an appendable sink. The in-memory list is the authoritative
 * read model; [sink] is how records escape the process.
 */
class ChainWitness(
    private val algorithm: String = Digests.best(),
    private val sink: WitnessSink = WitnessSink.None,
    private val clock: () -> Long = System::currentTimeMillis,
) : Witness {

    private val lock = ReentrantLock()
    private val records = ArrayList<WitnessRecord>()
    private var headHash: String = WitnessRecord.GENESIS

    init {
        sink.replay { records.add(it); headHash = it.hash }
    }

    override fun record(layer: Layer, summary: String, payload: ByteArray): String =
        lock.withLock {
            val ts = clock()
            val payloadHash = Digests.hex(algorithm, payload)
            val hash = link(headHash, layer, ts, payloadHash)
            val rec = WitnessRecord(
                seq = records.size.toLong(),
                layer = layer,
                timestamp = ts,
                summary = summary,
                payloadHash = payloadHash,
                prevHash = headHash,
                hash = hash,
            )
            records.add(rec)
            headHash = hash
            sink.append(rec)
            hash
        }

    override fun head(): String = lock.withLock { headHash }

    override fun size(): Long = lock.withLock { records.size.toLong() }

    override fun read(fromSeq: Long, limit: Int): List<WitnessRecord> = lock.withLock {
        if (fromSeq >= records.size) return emptyList()
        val start = fromSeq.toInt().coerceAtLeast(0)
        val end = (start + limit).coerceAtMost(records.size)
        ArrayList(records.subList(start, end))
    }

    override fun verify(): Long? = lock.withLock {
        var prev = WitnessRecord.GENESIS
        for (r in records) {
            if (r.prevHash != prev) return r.seq
            if (r.hash != link(prev, r.layer, r.timestamp, r.payloadHash)) return r.seq
            prev = r.hash
        }
        null
    }

    private fun link(prev: String, layer: Layer, ts: Long, payloadHash: String): String =
        Digests.hex(
            algorithm,
            prev.toByteArray(),
            layer.name.toByteArray(),
            ts.toString().toByteArray(),
            payloadHash.toByteArray(),
        )
}

/** Where witness records are persisted. Append-only by contract, not just by habit. */
interface WitnessSink {
    fun append(record: WitnessRecord)
    fun replay(consume: (WitnessRecord) -> Unit)

    object None : WitnessSink {
        override fun append(record: WitnessRecord) = Unit
        override fun replay(consume: (WitnessRecord) -> Unit) = Unit
    }
}
