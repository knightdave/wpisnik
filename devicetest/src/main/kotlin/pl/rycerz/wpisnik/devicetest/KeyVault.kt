package pl.rycerz.wpisnik.devicetest

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val KEYSTORE = "AndroidKeyStore"
private const val KEY_ALIAS = "pl.rycerz.wpisnik.devicetest.ssh"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val IV_BYTES = 12
private const val TAG_BITS = 128
private val keyLock = Any()

/** An OpenSSH private key sealed with AES-GCM: a 12-byte IV followed by the ciphertext and tag. */
class KeyVault(private val file: File, private val key: () -> SecretKey = ::keystoreKey) {
    fun store(privateKey: ByteArray): Boolean {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key()) // AndroidKeyStore chooses a fresh IV.
            val iv = cipher.iv
            if (iv.size != IV_BYTES) return false
            val ciphertext = cipher.doFinal(privateKey)
            val target = file.absoluteFile.toPath()
            val temp = Files.createTempFile(target.parent, "wpisnik-key-", ".tmp")
            try {
                FileOutputStream(temp.toFile()).use {
                    it.write(iv)
                    it.write(ciphertext)
                    it.fd.sync()
                }
                Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
                true
            } finally {
                Files.deleteIfExists(temp)
            }
        } catch (_: IOException) {
            false
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: ProviderException) {
            false
        }
    }

    fun load(): ByteArray? {
        return try {
            val sealed = file.readBytes()
            if (sealed.size < IV_BYTES + TAG_BITS / Byte.SIZE_BITS) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
            cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
        } catch (_: IOException) {
            null
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: ProviderException) {
            null
        }
    }
}

private fun keystoreKey(): SecretKey = synchronized(keyLock) {
    val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
    (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@synchronized it }
    val spec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .setUserAuthenticationRequired(false)
        .build()
    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply { init(spec) }.generateKey()
}
