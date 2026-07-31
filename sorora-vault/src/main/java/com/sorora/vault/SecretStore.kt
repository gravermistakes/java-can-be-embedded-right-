package com.sorora.vault

import android.content.Context
import android.util.Base64
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Sealed-bytes storage on top of SharedPreferences.
 *
 * Plain SharedPreferences is safe here precisely because it never receives
 * plaintext — [KeystoreVault] seals with a non-exportable Keystore key before
 * anything reaches this class. The file is ciphertext plus metadata.
 */
class SharedPrefsSecretStore(context: Context) : SecretStore {

    private val prefs = context.applicationContext
        .getSharedPreferences("sorora.vault", Context.MODE_PRIVATE)
    private val lock = ReentrantLock()

    override fun save(key: String, sealed: SealedSecret, provider: String, now: Long) =
        lock.withLock {
            prefs.edit()
                .putString(iv(key), sealed.iv.b64())
                .putString(ct(key), sealed.ciphertext.b64())
                .putString(prov(key), provider)
                .putLong(created(key), now)
                .putStringSet(KEYS, keySet() + key)
                .apply()
        }

    override fun load(key: String): SealedSecret? = lock.withLock {
        val iv = prefs.getString(iv(key), null)?.unb64() ?: return null
        val ct = prefs.getString(ct(key), null)?.unb64() ?: return null
        SealedSecret(iv, ct)
    }

    override fun delete(key: String) = lock.withLock {
        prefs.edit()
            .remove(iv(key))
            .remove(ct(key))
            .remove(prov(key))
            .remove(created(key))
            .remove(used(key))
            .remove(holders(key))
            .putStringSet(KEYS, keySet() - key)
            .apply()
    }

    override fun touch(key: String, now: Long) = lock.withLock {
        prefs.edit().putLong(used(key), now).apply()
    }

    override fun list(): List<SecretMetadata> = lock.withLock {
        keySet().sorted().map { key ->
            SecretMetadata(
                key = key,
                provider = prefs.getString(prov(key), "unknown").orEmpty(),
                createdAt = prefs.getLong(created(key), 0L),
                lastUsedAt = prefs.getLong(used(key), 0L).takeIf { it > 0L },
                holders = prefs.getStringSet(holders(key), emptySet())?.toList().orEmpty(),
            )
        }
    }

    /** Records that [moduleId] holds a grant against [key], for the Vault tab. */
    fun addHolder(key: String, moduleId: String) = lock.withLock {
        val current = prefs.getStringSet(holders(key), emptySet()).orEmpty()
        prefs.edit().putStringSet(holders(key), current + moduleId).apply()
    }

    fun removeHolder(key: String, moduleId: String) = lock.withLock {
        val current = prefs.getStringSet(holders(key), emptySet()).orEmpty()
        prefs.edit().putStringSet(holders(key), current - moduleId).apply()
    }

    private fun keySet(): Set<String> = prefs.getStringSet(KEYS, emptySet()).orEmpty()

    private fun iv(key: String) = "$key.iv"
    private fun ct(key: String) = "$key.ct"
    private fun prov(key: String) = "$key.provider"
    private fun created(key: String) = "$key.created"
    private fun used(key: String) = "$key.used"
    private fun holders(key: String) = "$key.holders"

    private fun ByteArray.b64(): String = Base64.encodeToString(this, Base64.NO_WRAP)
    private fun String.unb64(): ByteArray = Base64.decode(this, Base64.NO_WRAP)

    private companion object {
        const val KEYS = "__keys__"
    }
}

/**
 * Last line of defence against a secret leaving by accident.
 *
 * Sits in front of every log sink and every outbound inference request, because the
 * realistic leak is not an attacker reading the Keystore — it is a key getting
 * pasted into a prompt and shipped to a provider.
 */
class Redactor {

    private val lock = ReentrantLock()
    private val watched = LinkedHashSet<String>()

    /** Values shorter than this are too collision-prone to blind-replace in text. */
    fun watch(value: String) {
        if (value.length < MIN_WATCH_LENGTH) return
        lock.withLock { watched.add(value) }
    }

    fun unwatch(value: String) = lock.withLock { watched.remove(value); Unit }

    fun redact(text: String): String {
        val snapshot = lock.withLock { watched.toList() }
        var result = text
        for (secret in snapshot) {
            if (result.contains(secret)) {
                result = result.replace(secret, "«redacted:${fingerprint(secret)}»")
            }
        }
        return result
    }

    /**
     * A stable short tag so redacted occurrences of the *same* secret are visibly
     * the same one, without revealing it.
     */
    private fun fingerprint(secret: String): String =
        com.sorora.core.Digests
            .hex(com.sorora.core.Digests.SHA_256, secret.toByteArray())
            .take(8)

    private companion object {
        const val MIN_WATCH_LENGTH = 8
    }
}
