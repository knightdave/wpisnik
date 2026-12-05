package pl.rycerz.wpisnik.core.git

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.StreamCorruptedException
import java.security.KeyPair
import javax.crypto.AEADBadTagException
import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.config.keys.FilePasswordProvider
import org.apache.sshd.common.config.keys.FilePasswordProvider.ResourceDecodeResult
import org.apache.sshd.common.config.keys.KeyEntryResolver
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.loader.openssh.OpenSSHKeyPairResourceParser
import org.apache.sshd.common.config.keys.loader.openssh.OpenSSHKdfOptions
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.digest.BuiltinDigests
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.SessionContext
import org.apache.sshd.common.signature.BuiltinSignatures

object SshKeys {
    class Generated(val privateKey: ByteArray, val publicLine: String) {
        override fun toString(): String = "Generated($publicLine, privateKey=<redacted>)"
    }

    sealed interface Imported {
        class Ok(val privateKey: ByteArray, val publicLine: String) : Imported {
            override fun toString(): String = "Ok($publicLine, privateKey=<redacted>)"
        }
        data object NeedsPassphrase : Imported
        data object WrongPassphrase : Imported
        data object Unsupported : Imported
    }

    private val openSshMarker = "-----BEGIN OPENSSH PRIVATE KEY-----".toByteArray()

    fun generateEd25519(comment: String): Generated {
        val pair = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
        return Generated(writeUnencrypted(pair, comment), PublicKeyEntry.toString(pair.public) + " " + comment)
    }

    fun import(keyFile: ByteArray, passphrase: CharArray?): Imported {
        if (!keyFile.hasOpenSshMarker()) return Imported.Unsupported

        return try {
            val provider = OpenSshPasswordProvider(passphrase)
            val pairs = keyFile.inputStream().use { stream ->
                SingleKeyParser.loadKeyPairs(null, NamedResource.ofName("imported"), provider, stream)
            }
            val pair = pairs.singleOrNull() ?: return Imported.Unsupported
            if (!pair.canVerifyOwnSignature()) return Imported.Unsupported
            Imported.Ok(writeUnencrypted(pair, ""), PublicKeyEntry.toString(pair.public))
        } catch (_: NeedsPassphraseSignal) {
            Imported.NeedsPassphrase
        } catch (_: WrongPassphraseSignal) {
            Imported.WrongPassphrase
        } catch (_: Exception) {
            Imported.Unsupported
        }
    }

    fun fingerprint(publicLine: String): String {
        val key = PublicKeyEntry.parsePublicKeyEntry(publicLine).resolvePublicKey(null, null, null)
        return KeyUtils.getFingerPrint(BuiltinDigests.sha256, key)
    }

    private fun KeyPair.canVerifyOwnSignature(): Boolean {
        val type = KeyUtils.getKeyType(public)
        val factory = when (type) {
            KeyPairProvider.SSH_RSA -> BuiltinSignatures.rsaSHA256
            else -> BuiltinSignatures.fromFactoryName(type) ?: return false
        }
        val signature = factory.create()
        val message = "Wpisnik SSH key import".toByteArray()
        signature.initSigner(null, private)
        signature.update(null, message)
        val proof = signature.sign(null)
        signature.initVerifier(null, public)
        signature.update(null, message)
        return signature.verify(null, proof)
    }

    private object SingleKeyParser : OpenSSHKeyPairResourceParser() {
        override fun resolveKdfOptions(
            session: SessionContext?, resourceKey: NamedResource, beginMarker: String, endMarker: String,
            stream: InputStream, headers: Map<String, String>,
        ): OpenSSHKdfOptions {
            val options = super.resolveKdfOptions(session, resourceKey, beginMarker, endMarker, stream, headers)
            // sshd passes a decoded in-memory envelope. Its next field sizes the public-key list.
            stream.mark(Int.SIZE_BYTES)
            if (KeyEntryResolver.decodeInt(stream) != 1) throw StreamCorruptedException("Expected one SSH key")
            stream.reset()
            return options
        }
    }

    private fun writeUnencrypted(pair: KeyPair, comment: String): ByteArray {
        val out = ByteArrayOutputStream()
        OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(pair, comment, null, out)
        return out.toByteArray()
    }

    private fun ByteArray.hasOpenSshMarker(): Boolean {
        // Scan the bytes rather than making an immutable String of the key file.
        for (start in 0..(size - openSshMarker.size)) {
            if (openSshMarker.indices.all { this[start + it] == openSshMarker[it] }) return true
        }
        return false
    }

    private class OpenSshPasswordProvider(private val passphrase: CharArray?) : FilePasswordProvider {
        // sshd asks only for encrypted keys. Never give it a null provider or empty password:
        // both would reach FailedLoginException, which Android does not have.
        override fun getPassword(session: SessionContext?, resourceKey: NamedResource?, retryIndex: Int): String =
            passphrase?.takeIf { it.isNotEmpty() }?.concatToString() ?: throw NeedsPassphraseSignal()

        override fun handleDecodeAttemptResult(
            session: SessionContext?,
            resourceKey: NamedResource?,
            retryIndex: Int,
            password: String?,
            err: Exception?,
        ): ResourceDecodeResult {
            // Recognize a checkint mismatch only during encrypted decoding. An unencrypted
            // key with mismatched checkints is malformed, not a bad passphrase.
            if (err is AEADBadTagException ||
                (err is StreamCorruptedException && err.message?.startsWith("Mismatched private key check values") == true)
            ) {
                throw WrongPassphraseSignal()
            }
            return ResourceDecodeResult.TERMINATE
        }
    }

    private class NeedsPassphraseSignal : IOException()
    private class WrongPassphraseSignal : IOException()
}
