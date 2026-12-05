package pl.rycerz.wpisnik.core.git

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SshKeysTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun generatedPublicLineIsAcceptedBySshKeygen() {
        val generated = SshKeys.generateEd25519("test@wpisnik")
        val line = generated.publicLine
        assertTrue(line, line.matches(Regex("^ssh-ed25519 [A-Za-z0-9+/]+=* test@wpisnik$")))
        val pub = tmp.newFile("k.pub").apply { writeText("$line\n") }
        val out = sshKeygen("-l", "-f", pub.path).trim()
        assertTrue(out, out.matches(Regex("^256 SHA256:[A-Za-z0-9+/]{43} test@wpisnik \\(ED25519\\)$")))
        assertEquals(out.split(" ")[1], SshKeys.fingerprint(line))
    }

    @Test fun privateKeyRoundTripsThroughOpenSshFormat() {
        val generated = SshKeys.generateEd25519("test@wpisnik")
        assertTrue(generated.privateKey.decodeToString().startsWith("-----BEGIN OPENSSH PRIVATE KEY-----"))
        val file = writePrivateKey("k", generated.privateKey)
        val expected = twoFields(generated.publicLine)
        assertEquals(expected, twoFields(sshKeygen("-y", "-f", file.path)))
        val imported = SshKeys.import(generated.privateKey, null) as SshKeys.Imported.Ok
        assertEquals(expected, imported.publicLine)
    }

    @Test fun importOfPassphraseKeyAnswersOkWrongOrNeeds() {
        val key = File(tmp.root, "pp")
        sshKeygen("-q", "-t", "ed25519", "-N", "right horse", "-C", "imported@test", "-f", key.path)
        val bytes = key.readBytes()
        val expected = twoFields(File("${key.path}.pub").readText())
        val ok = SshKeys.import(bytes, "right horse".toCharArray()) as SshKeys.Imported.Ok
        assertEquals(expected, ok.publicLine)
        assertEquals(SshKeys.Imported.Ok::class, SshKeys.import(ok.privateKey, null)::class)
        // A failed assertion must not print an unexpected Ok and its private key.
        assertTrue(SshKeys.import(bytes, "wrong".toCharArray()) === SshKeys.Imported.WrongPassphrase)
        assertTrue(SshKeys.import(bytes, null) === SshKeys.Imported.NeedsPassphrase)
        assertTrue(SshKeys.import(bytes, CharArray(0)) === SshKeys.Imported.NeedsPassphrase)

        val stored = writePrivateKey("stored", ok.privateKey)
        assertEquals(expected, twoFields(sshKeygen("-y", "-P", "", "-f", stored.path)))
    }

    @Test fun importOfOtherFormatsIsUnsupported() {
        val pem = File(tmp.root, "pem")
        sshKeygen("-q", "-t", "rsa", "-b", "2048", "-m", "PEM", "-N", "", "-f", pem.path)
        assertTrue(SshKeys.import(pem.readBytes(), null) === SshKeys.Imported.Unsupported)
        assertTrue(SshKeys.import("not a key".toByteArray(), null) === SshKeys.Imported.Unsupported)
    }

    @Test fun keyResultsRedactTheirStringRepresentations() {
        val sample = byteArrayOf(1, 2, 3)
        assertEquals("Generated(sample, privateKey=<redacted>)", SshKeys.Generated(sample, "sample").toString())
        assertEquals("Ok(sample, privateKey=<redacted>)", SshKeys.Imported.Ok(sample, "sample").toString())
    }

    @Test fun importRejectsAnUnrelatedOuterPublicKey() {
        val key = SshKeys.generateEd25519("first")
        val other = SshKeys.generateEd25519("second")
        val otherPublic = Base64.getDecoder().decode(other.publicLine.split(" ")[1])
        val mismatched = editEnvelope(key.privateKey) { buffer ->
            assertEquals(1, buffer.int)
            assertEquals(otherPublic.size, buffer.int)
            buffer.put(otherPublic)
        }
        assertTrue(SshKeys.import(mismatched, null) === SshKeys.Imported.Unsupported)
    }

    @Test fun importRejectsAnEmptyEnvelopeAlongsideAValidOne() {
        val key = SshKeys.generateEd25519("test")
        val empty = editEnvelope(key.privateKey) { it.putInt(0) }
        assertTrue(SshKeys.import(empty + key.privateKey, null) === SshKeys.Imported.Unsupported)
    }

    @Test fun importOfAeadKeyChecksThePassphrase() {
        val key = File(tmp.root, "gcm")
        sshKeygen("-q", "-t", "ed25519", "-Z", "aes256-gcm@openssh.com", "-N", "fixture", "-f", key.path)
        val bytes = key.readBytes()
        val ok = SshKeys.import(bytes, "fixture".toCharArray()) as SshKeys.Imported.Ok
        assertEquals(twoFields(File(key.path + ".pub").readText()), ok.publicLine)
        assertTrue(SshKeys.import(bytes, "wrong".toCharArray()) === SshKeys.Imported.WrongPassphrase)
    }

    @Test fun matchingRsaAndEcdsaKeysRemainImportable() {
        for (type in listOf("rsa", "ecdsa")) {
            val file = File(tmp.root, type)
            sshKeygen("-q", "-t", type, "-N", "", "-f", file.path)
            val imported = SshKeys.import(file.readBytes(), null) as SshKeys.Imported.Ok
            assertEquals(twoFields(File(file.path + ".pub").readText()), imported.publicLine)
        }
    }

    private fun editEnvelope(key: ByteArray, editFromKeyCount: (ByteBuffer) -> Unit): ByteArray {
        val lines = key.decodeToString().trim().lines()
        val bytes = Base64.getDecoder().decode(lines.drop(1).dropLast(1).joinToString(""))
        val buffer = ByteBuffer.wrap(bytes)
        buffer.position("openssh-key-v1".length + 1)
        repeat(3) { // cipher name, KDF name, KDF options
            val length = buffer.int
            buffer.position(buffer.position() + length)
        }
        editFromKeyCount(buffer)
        val body = Base64.getEncoder().encodeToString(bytes)
        return "${lines.first()}\n$body\n${lines.last()}\n".toByteArray()
    }

    private fun twoFields(line: String): String = line.trim().split(" ").take(2).joinToString(" ")

    private fun writePrivateKey(name: String, bytes: ByteArray): File = tmp.newFile(name).apply {
        Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rw-------"))
        writeBytes(bytes)
    }

    private fun sshKeygen(vararg args: String): String {
        val stdout = tmp.newFile()
        val home = tmp.newFolder()
        val process = ProcessBuilder("ssh-keygen", *args).apply {
            environment().apply {
                clear()
                put("PATH", checkNotNull(System.getenv("PATH")))
                put("HOME", home.path)
                put("LC_ALL", "C")
            }
            // File redirection avoids blocking on a full pipe before the timed wait.
            redirectOutput(stdout)
            redirectError(ProcessBuilder.Redirect.DISCARD)
        }.start()
        try {
            process.outputStream.close()
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                throw AssertionError("ssh-keygen did not exit within 30 seconds")
            }
            assertEquals("ssh-keygen exit status", 0, process.exitValue())
            return stdout.readText()
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
