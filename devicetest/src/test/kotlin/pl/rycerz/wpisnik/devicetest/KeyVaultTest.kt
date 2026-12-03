package pl.rycerz.wpisnik.devicetest

import java.io.File
import javax.crypto.KeyGenerator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.core.git.SshKeys

class KeyVaultTest {
    @get:Rule val tmp = TemporaryFolder()
    private val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun storedKeyRoundTripsAndIsNotPlain() {
        val file = File(tmp.root, "ssh-key.enc")
        val secret = SshKeys.generateEd25519("t").privateKey
        assertTrue(KeyVault(file) { aes }.store(secret))
        assertArrayEquals(secret, KeyVault(file) { aes }.load())
        val first = file.readBytes()
        assertFalse(String(first, Charsets.ISO_8859_1).contains("OPENSSH PRIVATE KEY"))

        // The same key can be stored again, but GCM must not reuse its IV.
        assertTrue(KeyVault(file) { aes }.store(secret))
        assertFalse(first.copyOf(12).contentEquals(file.readBytes().copyOf(12)))
        assertArrayEquals(secret, KeyVault(file) { aes }.load())
    }

    @Test fun failedStoresPreserveExistingDataAndCleanUpStaging() {
        val file = File(tmp.root, "ssh-key.enc")
        val key = "stored".toByteArray()
        val vault = KeyVault(file) { aes }
        assertTrue(vault.store(key))
        val failedKey = KeyVault(file) { throw java.security.KeyStoreException() }
        assertFalse(failedKey.store("replacement".toByteArray()))
        assertArrayEquals(key, vault.load())

        val directory = tmp.newFolder("occupied")
        val sentinel = File(directory, "sentinel").apply { writeText("keep") }
        assertFalse(KeyVault(directory) { aes }.store(key))
        assertEquals("keep", sentinel.readText())
        assertEquals(setOf(file.name, directory.name), tmp.root.list()!!.toSet())
    }

    @Test fun missingOrTamperedFileLoadsNothing() {
        val file = File(tmp.root, "ssh-key.enc")
        val vault = KeyVault(file) { aes }
        assertNull(vault.load())
        assertTrue(vault.store("x".toByteArray()))
        val stored = file.readBytes()
        for (index in listOf(0, stored.lastIndex)) {
            file.writeBytes(stored.copyOf().also { it[index] = (it[index] + 1).toByte() })
            assertNull(vault.load())
        }
        file.writeBytes(stored.copyOf(stored.size - 1))
        assertNull(vault.load())
        file.writeBytes(ByteArray(5))
        assertNull(vault.load())
    }
}
