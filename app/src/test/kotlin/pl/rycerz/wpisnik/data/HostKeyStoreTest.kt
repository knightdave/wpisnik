package pl.rycerz.wpisnik.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.GitTestServer
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteSpec
import pl.rycerz.wpisnik.core.git.SiteRepoBuilder
import pl.rycerz.wpisnik.core.git.SshKeys
import java.io.File

fun HostKeyStore.trustForTest(offer: HostKeyOffer) { accept(offer); assertEquals(HostKeyStore.PinResult.PINNED, pin(challenge(offer)!!)) }

class HostKeyStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(120)
    private val a = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43))
    private val b = a.copy(fingerprint = "SHA256:" + "B".repeat(43))
    private val c = a.copy(fingerprint = "SHA256:" + "C".repeat(43))
    private val ecdsa = a.copy(keyType = "ecdsa-sha2-nistp256", fingerprint = "SHA256:" + "E".repeat(43))
    private fun store() = HostKeyStore(File(tmp.root, "host-keys.json"))
    private fun fresh() = HostKeyStore(File(tmp.newFolder(), "host-keys.json"))
    private val unknown = HostKeyStore.Verdict.Unknown
    private val PINNED = HostKeyStore.PinResult.PINNED; private val STALE = HostKeyStore.PinResult.STALE

    @Test fun pinnedEqualKeyIsAccepted() {
        store().trustForTest(a); val s = store()
        assertTrue(s.accept(a)); assertEquals(HostKeyStore.Verdict.Trusted, s.verdict(a)); assertNull(s.challenge(a))   // nothing to confirm
    }
    @Test fun unknownKeyIsRefusedAndNotPinned() {
        val s = store(); assertFalse(s.accept(a)); assertFalse(s.accept(a))
        val shown = s.challenge(a)!!; assertEquals(a, shown.offered); assertEquals(unknown, shown.previous)
        assertEquals(unknown, store().verdict(a)); assertNull(store().mismatch("git.example.org", 22)); assertNull(s.challenge(b))   // b never seen
    }
    // Review Focus 3
    @Test fun differentKeyIsRefusedAndRecordedAcrossRestart() {
        store().trustForTest(a); val s = store(); assertFalse(s.accept(b))
        assertEquals(HostKeyStore.Verdict.Changed(a), s.verdict(b)); assertEquals(HostKeyStore.Verdict.Changed(a), s.challenge(b)!!.previous)
        assertEquals(HostKeyStore.Mismatch(a, b), store().mismatch("git.example.org", 22))   // a new instance: read from disk
        assertNull(store().challenge(b))                                                       // a restart keeps the record, not the sighting
        assertTrue(store().accept(a))
    }
    @Test fun anotherKeyTypeForAPinnedHostIsAChangeNotAFirstConnection() {
        val s = store(); s.trustForTest(a)
        assertFalse(s.accept(ecdsa)); assertEquals(HostKeyStore.Verdict.Changed(a), s.verdict(ecdsa))
        assertEquals(HostKeyStore.Mismatch(a, ecdsa), store().mismatch("git.example.org", 22))
        val shown = s.challenge(ecdsa)!!; assertEquals(HostKeyStore.Verdict.Changed(a), shown.previous)
        assertEquals(STALE, s.pin(shown.copy(previous = unknown)))                             // a first-connection Trust cannot add it
        assertEquals(PINNED, s.pin(shown)); assertEquals(HostKeyStore.Verdict.Changed(ecdsa), s.verdict(a))   // replaced: the old key is no longer trusted
    }
    @Test fun otherHostsAndPortsAreUnknown() {
        store().trustForTest(a)
        assertEquals(unknown, store().verdict(a.copy(port = 2222))); assertEquals(unknown, store().verdict(a.copy(host = "other.example.org")))
        assertNull(store().mismatch("git.example.org", 2222))
    }
    @Test fun pinIsACompareAndSetOnTheShownChallenge() {
        val s = store(); s.trustForTest(a)
        assertFalse(s.accept(b)); val shown = s.challenge(b)!!
        assertEquals(STALE, s.pin(shown.copy(previous = HostKeyStore.Verdict.Changed(ecdsa))))   // a dialog that showed another old key
        assertEquals(STALE, s.pin(shown.copy(observation = shown.observation - 1)))             // an older sighting
        assertEquals(STALE, s.pin(shown.copy(offered = c)))                                     // a key that sighting did not see
        assertEquals(PINNED, s.pin(shown)); assertEquals(STALE, s.pin(shown))                   // used up: the verdict is Trusted now
        assertTrue(store().accept(b)); assertFalse(store().accept(a)); assertEquals(HostKeyStore.Mismatch(b, a), store().mismatch("git.example.org", 22))
    }
    // R3-5: a newer sighting of any kind supersedes the challenge a dialog holds
    @Test fun newerSightingsSupersedeOlderChallenges() {
        val none = fresh(); none.accept(b); val showB = none.challenge(b)!!; none.accept(c)        // B then C, nothing pinned
        assertEquals(STALE, none.pin(showB)); assertEquals(unknown, none.verdict(b)); assertEquals(PINNED, none.pin(none.challenge(c)!!))
        val pinnedA = fresh(); pinnedA.trustForTest(a); pinnedA.accept(b); val showB2 = pinnedA.challenge(b)!!
        assertTrue(pinnedA.accept(a))                                                             // B then A, A pinned: a trusted sighting
        assertEquals(STALE, pinnedA.pin(showB2)); assertEquals(HostKeyStore.Verdict.Changed(a), pinnedA.verdict(b))
        val late = fresh(); late.accept(b); val tap = late.challenge(b)!!                         // a delayed tap: another dialog pinned C first
        late.accept(c); assertEquals(PINNED, late.pin(late.challenge(c)!!))
        assertEquals(STALE, late.pin(tap)); assertFalse(late.accept(b)); assertEquals(HostKeyStore.Verdict.Changed(c), late.verdict(b))
    }
    @Test fun conflictingRecordsCannotIdentifyAPreviousKey() {
        val keys = store()
        val other = a.copy(host = "other.example.invalid")
        val file = File(tmp.root, "host-keys.json")
        keys.trustForTest(a)
        keys.trustForTest(other)
        val records = Json.parseToJsonElement(file.readText()).jsonArray
        val alternate = Json.parseToJsonElement(records.first().toString().replace(a.fingerprint, b.fingerprint))
        file.writeText(JsonArray(records + alternate).toString())

        assertEquals(HostKeyStore.Verdict.Changed(null), keys.verdict(c))
        assertEquals(HostKeyStore.Verdict.Trusted, keys.verdict(other))
        assertFalse(keys.accept(c))
        assertEquals(PINNED, keys.pin(requireNotNull(keys.challenge(c))))
        val reopened = store()
        assertEquals(HostKeyStore.Verdict.Trusted, reopened.verdict(c))
        assertEquals(HostKeyStore.Verdict.Trusted, reopened.verdict(other))
        assertEquals(HostKeyStore.Verdict.Changed(c), reopened.verdict(a))
    }

    @Test fun successfulPinRetiresOnlyItsOwnChallenge() {
        val keys = store()
        val other = a.copy(port = 2222)
        assertFalse(keys.accept(a))
        val first = requireNotNull(keys.challenge(a))
        assertFalse(keys.accept(other))
        val pending = requireNotNull(keys.challenge(other))

        assertEquals(PINNED, keys.pin(first))
        assertNull(keys.challenge(a))
        assertEquals(STALE, keys.pin(first))
        assertEquals(pending, keys.challenge(other))

        assertFalse(keys.accept(b))
        val replacement = requireNotNull(keys.challenge(b))
        assertEquals(PINNED, keys.pin(replacement))
        assertNull(keys.challenge(b))
        assertEquals(PINNED, keys.pin(pending))
    }

    @Test fun failedEncodingKeepsThePreviousPin() {
        val keys = store()
        keys.trustForTest(a)
        val file = File(tmp.root, "host-keys.json")
        val previous = file.readBytes()
        val invalid = b.copy(keyType = "invalid\uD800")
        assertFalse(keys.accept(invalid))
        assertEquals(HostKeyStore.PinResult.WRITE_FAILED, keys.pin(requireNotNull(keys.challenge(invalid))))
        assertTrue(previous.contentEquals(file.readBytes()))
        assertEquals(HostKeyStore.Verdict.Trusted, store().verdict(a))
    }

    @Test fun unreadablePinFileRefusesEverythingAndIsNotAFirstConnection() {
        store().trustForTest(a); File(tmp.root, "host-keys.json").writeText("{"); val s = store()
        assertFalse(s.accept(a)); assertEquals(HostKeyStore.Verdict.Changed(null), s.verdict(a))
        val shown = s.challenge(a)!!; assertEquals(HostKeyStore.Verdict.Changed(null), shown.previous)
        assertEquals(STALE, s.pin(shown.copy(previous = unknown))); assertEquals(PINNED, s.pin(shown)); assertTrue(s.accept(a))
    }
    @Test fun unreadableChangeRecordsSurviveAnotherHostMismatch() {
        val keys = store()
        val other = a.copy(host = "other.example.invalid")
        val changedOther = other.copy(fingerprint = c.fingerprint)
        keys.trustForTest(a)
        keys.trustForTest(other)
        assertFalse(keys.accept(changedOther))
        val history = File(tmp.root, "host-key-changes.json")
        val original = history.readBytes()
        val incomplete = original.copyOf(original.size - 1)
        history.writeBytes(incomplete)

        assertFalse(keys.accept(b))
        assertEquals(HostKeyStore.Mismatch(a, b), keys.mismatch(a.host, a.port))
        assertTrue(incomplete.contentEquals(history.readBytes()))
        assertEquals(HostKeyStore.Verdict.Trusted, store().verdict(a))

        history.writeBytes(original)
        assertFalse(keys.accept(b))
        val reopened = store()
        assertEquals(HostKeyStore.Mismatch(a, b), reopened.mismatch(a.host, a.port))
        assertEquals(HostKeyStore.Mismatch(other, changedOther), reopened.mismatch(other.host, other.port))
    }

    @Test fun failedChangeRecordStillReportsTheChange() {
        assumeFalse(System.getProperty("user.name") == "root")
        val s = store(); s.trustForTest(a); tmp.root.setWritable(false)
        try { assertFalse(s.accept(b)); assertEquals(HostKeyStore.Verdict.Changed(a), s.verdict(b)); assertEquals(HostKeyStore.Mismatch(a, b), s.mismatch("git.example.org", 22)) }
        finally { tmp.root.setWritable(true) }
        File(tmp.root, "host-key-changes.json").apply { delete(); mkdirs(); File(this, "x").writeText("x") }   // R4-4: clearing the change record fails, the pin does not
        assertEquals(PINNED, s.pin(s.challenge(b)!!)); assertEquals(HostKeyStore.Verdict.Trusted, store().verdict(b)); assertNull(store().mismatch("git.example.org", 22))
    }
    // A stale dialog and a failed write are different answers
    @Test fun aFailedWriteIsNotStaleAndCanBeRetried() {
        assumeFalse(System.getProperty("user.name") == "root")
        val s = store(); s.accept(a); val shown = s.challenge(a)!!; tmp.root.setWritable(false)
        try { assertEquals(HostKeyStore.PinResult.WRITE_FAILED, s.pin(shown)); assertEquals(unknown, s.verdict(a)) }
        finally { tmp.root.setWritable(true) }
        assertEquals(PINNED, s.pin(shown))                                                      // still the newest sighting: Trust again works
    }
    @Test fun twoStepTrustAgainstARealServer() {
        GitTestServer(tmp.newFolder("srv")).use { s ->
            SiteRepoBuilder.build(s.root, "site"); val key = SshKeys.generateEd25519("t"); s.authorize(key.publicLine)
            val remote = RemoteSpec(s.sshUrl("site"), null, Auth.SshKey(key.privateKey)); val keys = store()
            val offer = assertThrows(GitError.HostKeyRejected::class.java) { Publishers.open(tmp.newFolder(), remote, keys).use { it.sync() } }.offer
            assertEquals(s.hostKeyFingerprint, offer.fingerprint)
            val shown = keys.challenge(offer)!!; assertEquals(unknown, shown.previous); assertEquals(PINNED, keys.pin(shown))
            Publishers.open(tmp.newFolder(), remote, store()).use { assertTrue(it.sync().filtered) }
        }
    }
}
