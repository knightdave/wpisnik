package pl.rycerz.wpisnik.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyStoreException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.LfsFailure
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.LfsTarget
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.SshKeys
import pl.rycerz.wpisnik.workedExample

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
        val url = "https://git.example.org/a.git"
        val address = RemoteAddress.parse(url)!!
        val secret = "s3cret pw\u0000\u017c\ud83d\ude42".toCharArray()
        val user = "ola\u0142"
        val ids = List(2) { store().stage(address, Auth.Password(user, secret)) }
        val (first, second) = ids.map { File(tmp.root, "$it.enc").readBytes() }
        assertFalse(first.copyOfRange(0, 12).contentEquals(second.copyOfRange(0, 12)))
        assertThrows(IOException::class.java) { store().stage(address, Auth.Password("invalid\u0000user", secret)) }
        val password = store().auth(Site(url, null, workedExample, credentialId = ids[0])) as Auth.Password
        assertEquals(user, password.user)
        assertTrue(secret.contentEquals(password.secret))
        assertFalse(first.toString(Charsets.ISO_8859_1).contains("s3cret"))
    }

    @Test fun siteSecretsAreBoundToOneAddressAndOneSlot() {
        val url = "https://git.example.org/a.git"
        val address = RemoteAddress.parse(url)!!
        val secret = "sample token".toCharArray()
        val credentials = store()
        val id = credentials.stage(address, Auth.Password("ola", secret))
        val site = Site(url, null, workedExample, credentialId = id)
        val file = File(tmp.root, "$id.enc")
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("sample token"))
        val loaded = store().auth(site) as Auth.Password
        assertEquals("ola", loaded.user)
        assertTrue(secret.contentEquals(loaded.secret))

        // A generated key is no substitute for this site's secret.
        credentials.ensureSshKey()
        assertThrows(CredentialsUnreadable::class.java) { credentials.auth(site.copy(credentialId = null)) }
        for (other in listOf("https://git.example.org/b.git", "https://else.example.org/a.git",
            "https://git.example.org:444/a.git", "ssh://git.example.org/a.git")) {
            assertThrows(CredentialsUnreadable::class.java) { credentials.auth(site.copy(address = other)) }
        }
        val other = credentials.stage(address, Auth.Password("ola", charArrayOf('y')))
        file.copyTo(File(tmp.root, "$other.enc"), overwrite = true)
        assertThrows(CredentialsUnreadable::class.java) { credentials.auth(site.copy(credentialId = other)) }
        assertThrows(CredentialsUnreadable::class.java) { credentials.auth(site.copy(credentialId = "../$id")) }
    }

    @Test fun photoAccessFollowsOneSiteAndOneExactEndpointAcrossRestarts() {
        val url = "https://git.example.org/a.git"
        val git = store().stage(RemoteAddress.parse(url)!!, Auth.Password("ola", charArrayOf('x')))
        val initial = Site(url, "main", workedExample, credentialId = git)
        fun sites() = SiteStore(tmp.root, retired = {}, credentials = store())
        val sites = sites()
        assertTrue(sites.create(initial))
        val host = "https://media.example.org:8443"
        val endpoint = LfsTarget(url, "$host/album", host)
        val storage = "https://store.example.org"
        val login = Auth.Password("photo-user", "photo-secret".toCharArray())
        assertTrue(sites.approvedPhotos(initial, endpoint, null).isEmpty())
        val ask = sites.photoRequest(initial, endpoint)!!
        assertFalse(sites.allowPhotos(ask, login) { it() })
        assertFalse(sites.allowPhotos(ask, null) { false })
        assertTrue(sites.approvedPhotos(initial, endpoint, null).isEmpty())
        assertTrue(sites.allowPhotos(ask, null) { it() })
        assertTrue(sites.allowPhotos(ask, login) { it() })
        val cold = sites()
        cold.sweep()
        assertArrayEquals(login.secret, cold.photoLogin(initial, endpoint)!!.secret)
        val saved = cold.load()!!.photoAccess!!
        val slot = File(tmp.root, "${saved.credentialId}.enc")
        val bytes = slot.readBytes()
        assertFalse(bytes.decodeToString().contains("photo-secret"))
        val record = File(tmp.root, "site.json").readText()
        for (text in listOf("photo-user", "photo-secret", "/album")) assertFalse(record.contains(text))
        slot.writeBytes(File(tmp.root, "$git.enc").readBytes())
        assertEquals(LfsProblem.Access, assertThrows(LfsFailure::class.java) {
            cold.photoLogin(initial, endpoint)
        }.problem)
        slot.writeBytes(bytes)
        assertEquals(setOf(host), cold.approvedPhotos(initial, endpoint, setOf(storage)))
        val objectAsk = cold.photoRequest(initial, endpoint.copy(origin = storage))!!
        assertFalse(cold.allowPhotos(objectAsk, login) { it() })
        assertTrue(cold.allowPhotos(objectAsk, null) { it() })
        assertEquals(setOf(host, storage), cold.approvedPhotos(initial, endpoint, setOf(storage)))
        // A batch with nothing to upload says nothing about the next storage destination.
        assertEquals(setOf(host, storage), cold.approvedPhotos(initial, endpoint, emptySet()))
        assertEquals(setOf(host, storage), cold.approvedPhotos(initial, endpoint, setOf(storage)))
        cold.approvedPhotos(initial, endpoint, setOf(host))
        assertEquals(setOf(host), cold.approvedPhotos(initial, endpoint, setOf(storage)))
        assertFalse(cold.allowPhotos(objectAsk, null) { it() })
        val changed = endpoint.copy(endpoint = "$host/other")
        assertTrue(cold.approvedPhotos(initial, changed, null).isEmpty())
        assertFalse(slot.exists())
        assertTrue(cold.approvedPhotos(initial, endpoint, null).isEmpty())
        assertFalse(cold.allowPhotos(ask, null) { it() })
        val again = cold.photoRequest(initial, endpoint)!!
        assertTrue(cold.allowPhotos(again, null) { it() })
        assertTrue(cold.allowPhotos(again, login) { it() })
        val active = cold.load()!!.photoAccess!!
        assertFalse(cold.forgetPhotos(saved))
        assertTrue(cold.forgetPhotos(active))
        assertFalse(File(tmp.root, "${active.credentialId}.enc").exists())
        assertEquals(initial, cold.load())
        assertEquals("ola", (store().auth(initial) as Auth.Password).user)
    }

    @Test fun photoDecisionsDoNotWaitForAnotherSend() {
        val site = Site("https://git.example.org/a.git", "main", workedExample)
        val sites = SiteStore(tmp.root)
        assertTrue(sites.create(site))
        val batch = LfsTarget(site.address, "https://git.example.org/a.git/info/lfs", "https://git.example.org")
        val host = "https://store.example.org"
        sites.approvedPhotos(site, batch, setOf(host))
        val request = sites.photoRequest(site, batch.copy(origin = host))!!
        assertTrue(sites.allowPhotos(request, null) { it() })
        val shown = sites.load()!!.photoAccess!!
        val lease = sites.lease(site)
        val worker = Executors.newSingleThreadExecutor()
        try {
            worker.submit<Unit> {
                assertFalse(sites.forgetPhotos(shown))
                assertFalse(sites.allowPhotos(request, null) { it() })
            }.get(2, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
            lease.release()
        }
        assertEquals(setOf(host), sites.approvedPhotos(site, batch, emptySet()))
        assertTrue(sites.forgetPhotos(shown))
    }

    @Test fun replacingASiteRetiresOnlyItsOldSecretAfterCommit() {
        val credentials = store()
        fun sites() = SiteStore(tmp.root, retired = {}, credentials = credentials)
        val url = "https://git.example.org/a.git"
        fun stage() = credentials.stage(RemoteAddress.parse(url)!!, Auth.Password("ola", charArrayOf('x')))
        val initial = Site(url, null, workedExample, credentialId = stage())
        val sites = sites()
        assertTrue(sites.create(initial))
        val replacement = initial.copy(credentialId = stage(), generation = sites.newGeneration().name)
        val record = File(tmp.root, "site.json")
        val bytes = record.readBytes()
        record.writeText("{")
        sites().sweep()
        assertFalse(sites.save(replacement))
        credentials.auth(initial)
        credentials.auth(replacement)
        record.writeBytes(bytes)

        assertFalse(sites.update { replacement.copy(generation = initial.generation) })
        assertFalse(sites.update { replacement.copy(address = "https://else.example.org/a.git") })
        assertFalse(sites.update { replacement.copy(credentialId = null) })
        assertEquals(initial, sites.load())
        credentials.auth(initial)
        val orphan = stage()
        assertTrue(sites.update { replacement })
        assertThrows(CredentialsUnreadable::class.java) { credentials.auth(initial) }
        sites().sweep()
        assertThrows(CredentialsUnreadable::class.java) { credentials.auth(initial.copy(credentialId = orphan)) }
        val current = sites().load()!!
        assertEquals(replacement, current)
        assertTrue(store().auth(current) is Auth.Password)
        assertTrue(sites.clear())
        assertThrows(CredentialsUnreadable::class.java) { credentials.auth(current) }
        assertFalse(sites.create(replacement))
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
        val url = "https://git.example.org/a.git"
        val address = RemoteAddress.parse(url)!!
        val site = Site(url, null, workedExample, credentialId = store().stage(address, Auth.Password("a", charArrayOf('b'))))
        for (unable in listOf(wrongKey, locked)) assertThrows(CredentialsUnreadable::class.java) { unable.auth(site) }
        assertThrows(IOException::class.java) { locked.stage(address, Auth.Password("c", charArrayOf('d'))) }
        assertEquals("a", (store().auth(site) as Auth.Password).user)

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
        val address = RemoteAddress.parse("https://git.example.org/a.git")!!
        val password = Auth.Password("ola", marker.toCharArray())
        store().stage(address, password)
        val k = store().ensureSshKey()
        val g = SshKeys.generateEd25519("t")
        val imported = SshKeys.import(g.privateKey, null) as SshKeys.Imported.Ok
        assertTrue(k.toString() == "SshKey(${k.publicLine}, privateKey=<redacted>)")
        assertTrue(g.toString() == "Generated(${g.publicLine}, privateKey=<redacted>)")
        assertTrue(imported.toString() == "Ok(${imported.publicLine}, privateKey=<redacted>)")
        for (holder in listOf(k, g, imported)) {
            assertFalse(holder.javaClass.declaredMethods.any { it.name == "copy" || it.name == "component1" })
        }
        assertFalse(password.toString().contains(marker))
        tmp.root.walk().filter { it.isFile }.forEach {
            val raw = it.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(it.name, raw.contains(marker) || raw.contains("OPENSSH PRIVATE KEY"))
        }
    }

    @Test fun clearRemovesEverythingAndCanBeRetried() {
        store().ensureSshKey()
        passwordFile.writeBytes(ByteArray(3))
        val stage = File(tmp.root, "password.enc.tmp").apply { writeBytes(ByteArray(3)) }
        assertTrue(store().clear())
        assertEquals(CredentialStore.KeyRead.Missing, store().sshKey())
        assertFalse(passwordFile.exists())
        assertFalse(stage.exists())
        assertTrue(store().clear())

        val blocked = tmp.newFolder(sshFile.name)
        val entry = File(blocked, "entry").apply { writeText("test fixture") }
        passwordFile.writeBytes(ByteArray(3))
        assertFalse(store().clear())
        assertFalse(passwordFile.exists())
        assertTrue(entry.delete())
        assertTrue(store().clear())
        assertEquals(CredentialStore.KeyRead.Missing, store().sshKey())
    }
}
