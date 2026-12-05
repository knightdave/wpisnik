package pl.rycerz.wpisnik.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyStoreException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.core.git.SshKeys

class CredentialStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val aes = softwareKey()
    private val sshFile get() = File(tmp.root, "ssh-key.enc")
    private val passwordFile get() = File(tmp.root, "password.enc")
    private fun store() = CredentialStore(tmp.root) { aes }
    private fun present() = (store().sshKey() as CredentialStore.KeyRead.Present).key
    private fun softwareKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun keyIsMadeOnceStoredEncryptedAndReadBack() {
        assertEquals(CredentialStore.KeyRead.Missing, store().sshKey())
        val made = store().ensureSshKey()
        assertTrue(made.publicLine.startsWith("ssh-ed25519 "))
        assertTrue(made.publicLine.endsWith(" wpisnik"))
        assertEquals(made.publicLine, store().ensureSshKey().publicLine)
        val restored = present()
        assertEquals(made.publicLine, restored.publicLine)
        assertTrue(made.privateKey.contentEquals(restored.privateKey))
        assertEquals(listOf(sshFile.name), tmp.root.list()!!.toList())
        assertFalse(sshFile.readBytes().toString(Charsets.ISO_8859_1).contains("OPENSSH PRIVATE KEY"))
        val imported = SshKeys.import(restored.privateKey, null) as SshKeys.Imported.Ok
        assertEquals("${imported.publicLine} wpisnik", restored.publicLine)
    }

    @Test fun passwordRoundTripsAndIsNotPlain() {
        val secret = "s3cret pw\u0000\u017c\ud83d\ude42".toCharArray()
        val user = "ola\u0142"
        assertNull(store().password())
        assertTrue(store().savePassword(user, secret))
        val initial = passwordFile.readBytes()
        assertTrue(store().savePassword(user, secret))
        assertFalse(initial.copyOfRange(0, 12).contentEquals(passwordFile.readBytes().copyOfRange(0, 12)))
        assertFalse(store().savePassword("invalid\u0000user", secret))
        val password = store().password()!!
        assertEquals(user, password.user)
        assertTrue(secret.contentEquals(password.secret))
        assertFalse(passwordFile.readBytes().toString(Charsets.ISO_8859_1).contains("s3cret"))
    }

    @Test fun unreadableIsNotMissingAndIsNeverReplaced() {
        val original = store().ensureSshKey()
        val encrypted = sshFile.readBytes()
        val tampered = encrypted.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        sshFile.writeBytes(tampered)
        assertEquals(CredentialStore.KeyRead.Unreadable, store().sshKey())
        assertThrows(CredentialsUnreadable::class.java) { store().ensureSshKey() }
        assertTrue(tampered.contentEquals(sshFile.readBytes()))
        sshFile.writeBytes(ByteArray(5))
        assertEquals(CredentialStore.KeyRead.Unreadable, store().sshKey())

        sshFile.writeBytes(encrypted)
        val locked = CredentialStore(tmp.root) { throw KeyStoreException("disposable provider failure") }
        assertEquals(CredentialStore.KeyRead.Unreadable, locked.sshKey())
        assertThrows(CredentialsUnreadable::class.java) { locked.ensureSshKey() }
        assertThrows(IOException::class.java) { locked.newSshKey() }
        assertTrue(encrypted.contentEquals(sshFile.readBytes()))
        val other = softwareKey()
        val wrongKey = CredentialStore(tmp.root) { other }
        assertEquals(CredentialStore.KeyRead.Unreadable, wrongKey.sshKey())
        assertTrue(store().savePassword("a", charArrayOf('b')))
        assertNull(wrongKey.password())
        assertNull(locked.password())
        assertFalse(locked.savePassword("c", charArrayOf('d')))
        assertEquals("a", store().password()!!.user)

        sshFile.writeBytes(tampered)
        val replacement = store().newSshKey()
        assertNotEquals(original.publicLine, replacement.publicLine)
        assertEquals(replacement.publicLine, present().publicLine)
    }

    @Test fun unreadableFileEntryDoesNotTriggerKeyCreation() {
        val unavailable = CredentialStore(tmp.root) { throw AssertionError("must not request an AES key") }
        assertEquals(CredentialStore.KeyRead.Missing, unavailable.sshKey())
        assertTrue(sshFile.mkdir())
        assertEquals(CredentialStore.KeyRead.Unreadable, unavailable.sshKey())
        assertThrows(CredentialsUnreadable::class.java) { unavailable.ensureSshKey() }
        assertTrue(sshFile.isDirectory)

        assertTrue(sshFile.delete())
        Files.createSymbolicLink(sshFile.toPath(), File(tmp.root, "missing").toPath())
        assertEquals(CredentialStore.KeyRead.Unreadable, unavailable.sshKey())
        assertThrows(CredentialsUnreadable::class.java) { unavailable.ensureSshKey() }
        assertTrue(Files.isSymbolicLink(sshFile.toPath()))
    }

    @Test fun concurrentCallsMakeOneKey() {
        val s = store()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = List(8) { pool.submit<String> { s.ensureSshKey().publicLine } }
            val lines = tasks.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(1, lines.toSet().size)
            assertEquals(lines.first(), present().publicLine)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun failedWriteKeepsTheOldKey() {
        val old = store().ensureSshKey()
        val oldBytes = sshFile.readBytes()
        val temp = tmp.newFolder("ssh-key.enc.tmp")
        val obstruction = File(temp, "obstruction").apply { writeText("test fixture") }
        assertThrows(IOException::class.java) { store().newSshKey() }
        assertTrue(oldBytes.contentEquals(sshFile.readBytes()))
        assertEquals(old.publicLine, present().publicLine)
        assertEquals(old.publicLine, store().ensureSshKey().publicLine)

        assertTrue(obstruction.delete())
        assertTrue(temp.delete())
        val replacement = store().newSshKey()
        assertNotEquals(old.publicLine, replacement.publicLine)
        assertEquals(replacement.publicLine, present().publicLine)
        assertTrue(replacement.privateKey.contentEquals(present().privateKey))
    }

    @Test fun failedFirstWriteDoesNotReturnAnUnstoredKey() {
        val temp = tmp.newFolder("ssh-key.enc.tmp")
        val obstruction = File(temp, "obstruction").apply { writeText("test fixture") }
        assertThrows(IOException::class.java) { store().ensureSshKey() }
        assertEquals(CredentialStore.KeyRead.Missing, store().sshKey())
        assertTrue(obstruction.delete())
        assertTrue(temp.delete())
        val saved = store().ensureSshKey()
        assertEquals(saved.publicLine, present().publicLine)
    }

    @Test fun atomicWriteReplacesOrLeavesTheTargetAlone() {
        val target = tmp.newFolder("record")
        val entry = File(target, "entry").apply { writeText("original") }
        val stage = File(tmp.root, "record.tmp")
        val first = "first".toByteArray()
        assertFalse(atomicWrite(target, first))
        assertEquals("original", entry.readText())
        assertTrue(entry.delete())
        assertTrue(target.delete())
        stage.writeText("interrupted write")
        assertTrue(atomicWrite(target, first))
        assertTrue(atomicWrite(target, "replacement".toByteArray()))
        assertEquals("replacement", target.readText())
        assertFalse(stage.exists())
    }

    @Test fun secretsNeverLeave() {
        val marker = "SENTINEL-pw-7f3a"
        assertTrue(store().savePassword("ola", marker.toCharArray()))
        val k = store().ensureSshKey()
        val g = SshKeys.generateEd25519("t")
        val imported = SshKeys.import(g.privateKey, null) as SshKeys.Imported.Ok
        assertTrue(k.toString() == "SshKey(${k.publicLine}, privateKey=<redacted>)")
        assertTrue(g.toString() == "Generated(${g.publicLine}, privateKey=<redacted>)")
        assertTrue(imported.toString() == "Ok(${imported.publicLine}, privateKey=<redacted>)")
        for (holder in listOf(k, g, imported)) {
            assertFalse(holder.javaClass.declaredMethods.any { it.name == "copy" || it.name == "component1" })
        }
        assertFalse(store().password().toString().contains(marker))
        tmp.root.walk().filter { it.isFile }.forEach {
            val raw = it.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(it.name, raw.contains(marker) || raw.contains("OPENSSH PRIVATE KEY"))
        }
    }

    @Test fun clearRemovesEverythingAndCanBeRetried() {
        store().ensureSshKey()
        assertTrue(store().savePassword("ola", charArrayOf('a')))
        val stage = File(tmp.root, "password.enc.tmp").apply { writeBytes(ByteArray(3)) }
        assertTrue(store().clear())
        assertEquals(CredentialStore.KeyRead.Missing, store().sshKey())
        assertNull(store().password())
        assertFalse(stage.exists())
        assertTrue(store().clear())

        val blocked = tmp.newFolder(sshFile.name)
        val entry = File(blocked, "entry").apply { writeText("test fixture") }
        assertTrue(store().savePassword("ola", charArrayOf('a')))
        assertFalse(store().clear())
        assertFalse(passwordFile.exists())
        assertTrue(entry.delete())
        assertTrue(store().clear())
        assertEquals(CredentialStore.KeyRead.Missing, store().sshKey())
    }
}
