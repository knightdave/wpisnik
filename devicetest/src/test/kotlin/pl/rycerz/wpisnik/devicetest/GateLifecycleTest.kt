package pl.rycerz.wpisnik.devicetest

import org.junit.Assert.assertEquals
import org.junit.Test
import pl.rycerz.wpisnik.devicetest.GateLifecycle.Admission

class GateLifecycleTest {
    private val posted = ArrayDeque<() -> Unit>()
    private val emitted = mutableListOf<String>()
    private val gate = lifecycle("original")
    private val start = "WPISNIK-START keygen pid=42 nonce=the-same-nonce"
    private val done = "WPISNIK-DONE 1/1"

    @Test fun explicitLaunchesNeverReplaceOrRestartAnOwner() {
        assertEquals(Admission.START, gate.onCreate(restoring = false, savedOwnerId = null))
        gate.line(start)
        // onNewIntent bases refusal on delivery, not intent contents, even for the same nonce.
        assertEquals(Admission.REFUSE_WARM, gate.onNewIntent())
        assertEquals(Admission.REFUSE_WARM, gate.onCreate(restoring = false, savedOwnerId = null))
        assertEquals(Admission.REATTACH, gate.onCreate(restoring = true, savedOwnerId = gate.ownerId))
        gate.line(done)
        assertEquals(Admission.REFUSE_WARM, gate.onNewIntent())
        assertEquals(Admission.REFUSE_WARM, gate.onCreate(restoring = false, savedOwnerId = null))
        assertEquals(Admission.REATTACH, gate.onCreate(restoring = true, savedOwnerId = gate.ownerId))
        assertEquals(listOf(start, done), emitted)
    }

    @Test fun processRestoredWithoutTheOwnerRefusesAndCannotBecomeColdAgain() {
        assertEquals(Admission.START, gate.onCreate(restoring = false, savedOwnerId = null))
        val restored = lifecycle("replacement")
        assertEquals(Admission.REFUSE_RESTORE, restored.onCreate(restoring = true, savedOwnerId = gate.ownerId))
        assertEquals(Admission.REFUSE_WARM, restored.onNewIntent())
        assertEquals(Admission.REFUSE_WARM, restored.onCreate(restoring = false, savedOwnerId = null))
        assertEquals(emptyList<String>(), emitted)
    }

    @Test fun missingOrWrongRestorationIdCannotAttachToALiveOwner() {
        assertEquals(Admission.START, gate.onCreate(restoring = false, savedOwnerId = null))
        assertEquals(Admission.REFUSE_RESTORE, gate.onCreate(restoring = true, savedOwnerId = null))
        assertEquals(Admission.REFUSE_RESTORE, gate.onCreate(restoring = true, savedOwnerId = "other"))
        assertEquals(Admission.REATTACH, gate.onCreate(restoring = true, savedOwnerId = gate.ownerId))
    }

    @Test fun restoreWithoutSavedIdIsNotAColdLaunch() {
        assertEquals(Admission.REFUSE_RESTORE, gate.onCreate(restoring = true, savedOwnerId = null))
        assertEquals(Admission.REFUSE_WARM, gate.onCreate(restoring = false, savedOwnerId = null))
    }

    @Test fun reattachedViewGetsOrderedBacklogWithoutReloggingOrUpdatingDetachedViews() {
        val originalView = mutableListOf<String>()
        val replacementView = mutableListOf<String>()
        val showOriginal: (String) -> Unit = { originalView += it }
        val showReplacement: (String) -> Unit = { replacementView += it }
        val pubkey = "WPISNIK-PUBKEY ssh-ed25519 synthetic"
        val check = "WPISNIK-CHECK 1 PASS keygen: stored encrypted SSH key"
        val lines = listOf(start, pubkey, check, done)

        assertEquals(Admission.START, gate.onCreate(restoring = false, savedOwnerId = null))
        gate.line(start)
        gate.attach(showOriginal)
        gate.line(pubkey)
        assertEquals(1, posted.size)
        gate.detach(showOriginal)
        flush()
        assertEquals(listOf("$start\n"), originalView)

        assertEquals(Admission.REATTACH, gate.onCreate(restoring = true, savedOwnerId = gate.ownerId))
        gate.attach(showReplacement)
        assertEquals(listOf("$start\n$pubkey\n"), replacementView)
        gate.detach(showOriginal) // Old Activity teardown cannot detach the replacement.
        gate.line(check)
        gate.line(done)
        assertEquals(1, posted.size)
        flush()
        val finished = lines.joinToString(separator = "\n", postfix = "\n")
        assertEquals(finished, replacementView.last())
        gate.detach(showReplacement)
        assertEquals(Admission.REATTACH, gate.onCreate(restoring = true, savedOwnerId = gate.ownerId))
        gate.attach(showReplacement)
        assertEquals(finished, replacementView.last())
        assertEquals(lines, emitted)
    }

    @Test fun displayRetainsStartAndBoundedTailWithoutTruncatingLogcat() {
        val bounded = lifecycle("bounded", tailLimit = 18)
        assertEquals(Admission.START, bounded.onCreate(restoring = false, savedOwnerId = null))
        bounded.line(start)
        val longLine = "x".repeat(200)
        bounded.line(longLine)
        bounded.line(done)
        var displayed = ""
        bounded.attach { displayed = it }
        assertEquals("$start\n[Display truncated; see logcat for the full phase]\n$done\n", displayed)
        assertEquals(listOf(start, longLine, done), emitted)
    }

    private fun lifecycle(id: String, tailLimit: Int = 128 * 1024) = GateLifecycle(
        ownerId = id,
        postRefresh = { posted.addLast(it) },
        emit = { emitted += it },
        tailLimit = tailLimit,
    )

    private fun flush() {
        while (posted.isNotEmpty()) posted.removeFirst().invoke()
    }
}
