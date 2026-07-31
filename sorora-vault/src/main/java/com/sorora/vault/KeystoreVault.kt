package com.sorora.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.sorora.core.Capability
import com.sorora.core.Grant
import com.sorora.core.Layer
import com.sorora.core.SecretVault
import com.sorora.core.Witness
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** What the Vault tab renders. Deliberately contains nothing secret. */
data class SecretMetadata(
    val key: String,
    val provider: String,
    val createdAt: Long,
    val lastUsedAt: Long?,
    val holders: List<String>,
)

class GrantDenied(message: String) : SecurityException(message)

/**
 * Secrets sealed with a hardware-backed key that never leaves the Android Keystore.
 *
 * Two properties are load-bearing:
 *
 *  - The master key is non-exportable. Ciphertext lifted off the device is inert.
 *  - Callers borrow plaintext inside a closure and the buffer is zeroed on the way
 *    out, so a module cannot retain a key by holding the reference it was handed.
 *
 * Every access is witnessed. A secret read that does not appear in the ledger did
 * not happen through this class.
 */
class KeystoreVault(
    context: Context,
    private val witness: Witness,
    private val store: SecretStore = SharedPrefsSecretStore(context),
    private val clock: () -> Long = System::currentTimeMillis,
) : SecretVault {

    private val keyStore: KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    override suspend fun <T> withSecret(
        key: String,
        grant: Grant,
        use: suspend (ByteArray) -> T,
    ): T {
        if (grant.capabilityId != Capability.SECRET_READ.id) {
            deny(key, "grant is for '${grant.capabilityId}', not ${Capability.SECRET_READ.id}")
        }
        if (!grant.isValid(clock())) {
            deny(key, "grant expired")
        }
        if (grant.scope.isNotEmpty() && grant.scope != key && !key.startsWith("${grant.scope}.")) {
            deny(key, "grant scoped to '${grant.scope}'")
        }

        val sealed = store.load(key) ?: deny(key, "no such secret")
        val plaintext = unseal(sealed)
        witness.record(Layer.GOVERNANCE, "secret read: $key (scope=${grant.scope})")
        store.touch(key, clock())

        return try {
            use(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    fun put(key: String, provider: String, value: ByteArray) {
        store.save(key, seal(value), provider, clock())
        witness.record(Layer.GOVERNANCE, "secret stored: $key ($provider)")
        value.fill(0)
    }

    fun delete(key: String) {
        store.delete(key)
        witness.record(Layer.GOVERNANCE, "secret deleted: $key")
    }

    fun list(): List<SecretMetadata> = store.list()

    private fun seal(plaintext: ByteArray): SealedSecret {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, masterKey())
        return SealedSecret(iv = cipher.iv, ciphertext = cipher.doFinal(plaintext))
    }

    private fun unseal(sealed: SealedSecret): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, masterKey(), GCMParameterSpec(GCM_TAG_BITS, sealed.iv))
        return cipher.doFinal(sealed.ciphertext)
    }

    private fun masterKey(): SecretKey {
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun deny(key: String, reason: String): Nothing {
        witness.record(Layer.GOVERNANCE, "secret DENIED: $key — $reason")
        throw GrantDenied("access to '$key' denied: $reason")
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "sorora.vault.master"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}

data class SealedSecret(val iv: ByteArray, val ciphertext: ByteArray) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is SealedSecret &&
                iv.contentEquals(other.iv) &&
                ciphertext.contentEquals(other.ciphertext))

    override fun hashCode(): Int = 31 * iv.contentHashCode() + ciphertext.contentHashCode()
}

/** Persistence for sealed bytes. Never sees plaintext. */
interface SecretStore {
    fun save(key: String, sealed: SealedSecret, provider: String, now: Long)
    fun load(key: String): SealedSecret?
    fun delete(key: String)
    fun touch(key: String, now: Long)
    fun list(): List<SecretMetadata>
}
