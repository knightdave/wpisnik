package pl.rycerz.wpisnik.core.git

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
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
        assertEquals("Generated(<redacted>)", SshKeys.Generated(sample, "sample").toString())
        assertEquals("Ok(<redacted>)", SshKeys.Imported.Ok(sample, "sample").toString())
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
