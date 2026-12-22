package pl.rycerz.wpisnik.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.SshKeys

class CredentialsUnreadable : IOException("the stored credentials could not be read")

/**
 * One instance per process. Stores only AES-256-GCM ciphertext (with its IV) on disk.
 * The Android Keystore key is not bound to user presence; [key] can be injected for tests.
 */
class CredentialStore(private val dir: File, private val key: () -> SecretKey = ::keystoreKey) {
    class SshKey(val privateKey: ByteArray, val publicLine: String) {
        override fun toString(): String = "SshKey($publicLine, privateKey=<redacted>)"
    }

    sealed interface KeyRead {
        data object Missing : KeyRead
        data object Unreadable : KeyRead
        class Present(val key: SshKey) : KeyRead
    }

    private val sshFile = File(dir, "ssh-key.enc")
    private val passwordFile = File(dir, "password.enc")

    @Synchronized
    fun sshKey(site: Site? = null): KeyRead {
        val id = site?.credentialId
        if (site == null) return readKey(sshFile, null)
        val address = RemoteAddress.parse(site.address) ?: return KeyRead.Unreadable
        if (address.kind != RemoteAddress.Kind.SSH) return KeyRead.Unreadable
        if (id == null) return readKey(sshFile, null)
        if (!credentialIdPattern.matches(id)) return KeyRead.Unreadable
        val read = readKey(File(dir, "$id.enc"), binding(id, address))
        return if (read == KeyRead.Missing) KeyRead.Unreadable else read
    }

    private fun readKey(file: File, binding: ByteArray?): KeyRead = storageOperation {
        val path = file.toPath()
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return KeyRead.Missing
        }
        if (!attrs.isRegularFile) return KeyRead.Unreadable
        val privateKey = decrypt(Files.readAllBytes(path), binding) ?: return KeyRead.Unreadable
        when (val imported = SshKeys.import(privateKey, null)) {
            is SshKeys.Imported.Ok -> {
                imported.privateKey.fill(0) // The original decrypted bytes are the ones we return.
                val line = if (binding == null) "${imported.publicLine} $COMMENT" else imported.publicLine
                KeyRead.Present(SshKey(privateKey, line))
            }
            else -> {
                privateKey.fill(0)
                KeyRead.Unreadable
            }
        }
    } ?: KeyRead.Unreadable

    @Synchronized
    @Throws(IOException::class)
    fun ensureSshKey(): SshKey = when (val current = sshKey()) {
        KeyRead.Missing -> newSshKey()
        KeyRead.Unreadable -> throw CredentialsUnreadable()
        is KeyRead.Present -> current.key
    }

    /** Use only for an explicit request to replace the stored SSH identity. */
    @Synchronized
    @Throws(IOException::class)
    fun newSshKey(): SshKey {
        val generated = storageOperation { SshKeys.generateEd25519(COMMENT) }
            ?: throw IOException("the SSH key could not be generated")
        if (storageOperation { save(sshFile, generated.privateKey) } != true) {
            generated.privateKey.fill(0)
            throw IOException("the SSH key could not be saved")
        }
        return SshKey(generated.privateKey, generated.publicLine)
    }

    /** A slot belongs to one exact repository. Its file name and address are authenticated too. */
    @Synchronized
    internal fun stage(address: RemoteAddress, auth: Auth): String =
        stage(address, auth) { binding(it, address) }

    @Synchronized
    internal fun stageChild(parent: Site, child: ChildRepository, auth: Auth): ChildRepository {
        val address = requireNotNull(RemoteAddress.parse(child.address))
        val id = stage(address, auth) { child.copy(credentialId = it).binding(parent) }
        return child.copy(credentialId = id)
    }

    private fun stage(address: RemoteAddress, auth: Auth, context: (String) -> ByteArray): String {
        require((auth is Auth.Password) == (address.kind == RemoteAddress.Kind.HTTPS))
        val id = ByteArray(16).also { SecureRandom().nextBytes(it) }.toHexString()
        val bound = context(id)
        val file = File(dir, "$id.enc")
        val saved = storageOperation {
            Files.notExists(file.toPath(), NOFOLLOW_LINKS) && when (auth) {
                is Auth.Password -> writePassword(file, auth.user, auth.secret, bound)
                is Auth.SshKey -> save(file, auth.privateKey, binding = bound)
            }
        }
        if (saved != true) throw IOException("Could not save credentials")
        return id
    }

    /** Return a new owned copy. A caller never needs to hold this lock while using the secret. */
    @Synchronized
    internal fun auth(site: Site): Auth {
        val address = RemoteAddress.parse(site.address) ?: throw CredentialsUnreadable()
        val id = site.credentialId
        if (address.kind == RemoteAddress.Kind.SSH) {
            val key = sshKey(site) as? KeyRead.Present ?: throw CredentialsUnreadable()
            return Auth.SshKey(key.key.privateKey)
        }
        if (id == null || !credentialIdPattern.matches(id)) throw CredentialsUnreadable()
        return storageOperation { readPassword(File(dir, "$id.enc"), binding(id, address)) }
            ?: throw CredentialsUnreadable()
    }

    @Synchronized
    internal fun childAuth(site: Site, child: ChildRepository): Auth {
        if (!credentialIdPattern.matches(child.credentialId)) throw CredentialsUnreadable()
        val remote = RemoteAddress.parse(child.address) ?: throw CredentialsUnreadable()
        val file = File(dir, "${child.credentialId}.enc")
        val bound = child.binding(site)
        return when (remote.kind) {
            RemoteAddress.Kind.SSH -> {
                val key = readKey(file, bound) as? KeyRead.Present ?: throw CredentialsUnreadable()
                Auth.SshKey(key.key.privateKey)
            }
            RemoteAddress.Kind.HTTPS -> storageOperation { readPassword(file, bound) } ?: throw CredentialsUnreadable()
        }
    }

    // Use a distinct binding so a photo password can never replace a Git password, or vice versa.
    private fun photoBinding(id: String, endpoint: String) = "wpisnik/photos/v1/$id/$endpoint".encodeToByteArray()

    @Synchronized
    internal fun stagePhoto(endpoint: String, login: Auth.Password): String {
        if (login.user.isBlank() || login.user.any { it == ':' || it.isISOControl() } ||
            login.secret.isEmpty() || login.secret.any { it.isISOControl() }) throw CredentialsUnreadable()
        val id = ByteArray(16).also { SecureRandom().nextBytes(it) }.toHexString()
        val file = File(dir, "$id.enc")
        if (storageOperation {
                Files.notExists(file.toPath(), NOFOLLOW_LINKS) &&
                    writePassword(file, login.user, login.secret, photoBinding(id, endpoint))
            } != true) throw CredentialsUnreadable()
        return id
    }

    @Synchronized
    internal fun photoLogin(id: String, endpoint: String): Auth.Password {
        if (!credentialIdPattern.matches(id)) throw CredentialsUnreadable()
        return storageOperation { readPassword(File(dir, "$id.enc"), photoBinding(id, endpoint)) }
            ?: throw CredentialsUnreadable()
    }

    private fun binding(id: String, address: RemoteAddress) =
        "wpisnik/v1/$id/${address.kind}/${address.host}/${address.port}/${address.url}".encodeToByteArray()

    @Synchronized
    internal fun retire(id: String) {
        if (credentialIdPattern.matches(id)) storageOperation { Files.deleteIfExists(File(dir, "$id.enc").toPath()) }
    }

    /** Only at startup before any staging, or during an explicit clear. */
    @Synchronized
    internal fun sweepSlots(keep: String?, photos: String? = null, children: Set<String> = emptySet()): Boolean = storageOperation {
        if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) return true
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return false
        var cleared = true
        for (file in dir.listFiles() ?: return false) {
            val name = file.name.removeSuffix(".tmp")
            if (!name.endsWith(".enc") || !credentialIdPattern.matches(name.removeSuffix(".enc"))) continue
            if (file.name == "$keep.enc" || file.name == "$photos.enc" || file.name.removeSuffix(".enc") in children) continue
            if (storageOperation { Files.deleteIfExists(file.toPath()) } == null) cleared = false
        }
        cleared
    } ?: false

    @Synchronized
    fun password(): Auth.Password? = storageOperation { readPassword(passwordFile, null) }

    private fun readPassword(file: File, binding: ByteArray?): Auth.Password? {
        val path = file.toPath()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        val bytes = decrypt(Files.readAllBytes(path), binding) ?: return null
        return try {
            val separator = bytes.indexOf(0)
            if (separator < 0) return null
            val user = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, separator)).toString()
            val secret = Charsets.UTF_8.newDecoder().decode(
                ByteBuffer.wrap(bytes, separator + 1, bytes.size - separator - 1),
            )
            try {
                Auth.Password(user, CharArray(secret.remaining()).also { secret.get(it) })
            } finally {
                secret.array().fill('\u0000')
            }
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized
    fun savePassword(user: String, secret: CharArray): Boolean =
        storageOperation { writePassword(passwordFile, user, secret, null) } ?: false

    private fun writePassword(file: File, user: String, secret: CharArray, binding: ByteArray?): Boolean {
        if ('\u0000' in user) return false
        val text = CharArray(user.length + 1 + secret.size)
        user.toCharArray(text, 0)
        secret.copyInto(text, user.length + 1)
        return try {
            // Avoid making an immutable String of the password.
            val encoded = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text))
            try {
                save(file, encoded.array(), encoded.remaining(), binding)
            } finally {
                encoded.array().fill(0)
            }
        } finally {
            text.fill('\u0000')
        }
    }

    /** A failed deletion does not prevent attempting the others. Safe to retry. */
    @Synchronized
    fun clear(): Boolean {
        var cleared = sweepSlots(null)
        for (file in listOf(sshFile, passwordFile)) {
            for (path in listOf(file, File(dir, "${file.name}.tmp"))) {
                if (storageOperation { Files.deleteIfExists(path.toPath()) } == null) cleared = false
            }
        }
        return cleared
    }

    private fun save(file: File, plain: ByteArray, length: Int = plain.size, binding: ByteArray? = null): Boolean {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key()) // The provider generates a fresh IV for each write.
        if (binding != null) cipher.updateAAD(binding)
        val iv = cipher.iv
        if (iv.size != IV_BYTES) return false
        val encrypted = iv + cipher.doFinal(plain, 0, length)
        Files.createDirectories(dir.toPath())
        return atomicWrite(file, encrypted)
    }

    private fun decrypt(blob: ByteArray, binding: ByteArray? = null): ByteArray? {
        if (blob.size < IV_BYTES + TAG_BITS / Byte.SIZE_BITS) return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES))
        if (binding != null) cipher.updateAAD(binding)
        return cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
    }
}

internal val credentialIdPattern = Regex("[0-9a-f]{32}")

internal fun Auth.erase() {
    when (this) {
        is Auth.Password -> secret.fill('\u0000')
        is Auth.SshKey -> privateKey.fill(0)
    }
}

private const val COMMENT = "wpisnik"
private const val KEY_ALIAS = "pl.rycerz.wpisnik.credentials"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val IV_BYTES = 12
private const val TAG_BITS = 128

private inline fun <T> storageOperation(operation: () -> T): T? = try {
    operation()
} catch (_: IOException) {
    null
} catch (_: GeneralSecurityException) {
    null
} catch (_: ProviderException) {
    null
} catch (_: SecurityException) {
    null
}

@Synchronized
internal fun keystoreKey(): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
    val spec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build()
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
}
