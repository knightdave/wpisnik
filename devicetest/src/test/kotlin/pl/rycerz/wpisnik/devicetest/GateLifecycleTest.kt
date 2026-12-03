package pl.rycerz.wpisnik.devicetest

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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

    @Test fun closingRestoresThePolicyAfterTheLastFrameworkCallback() {
        checkPolicyRestoration(callbackFails = false)
    }

    @Test fun callbackFailureIsReportedAfterPolicyRestoration() {
        checkPolicyRestoration(callbackFails = true)
    }

    @Test fun lateStrictModeDeliveryIsCountedAndLoggedWithoutRunningTheFrameworkCallback() {
        val records = mutableListOf<String>()
        val listener = GateVmListener(CheckLog { records.add(it) }) {}
        listener.close()

        listener.execute { throw AssertionError("closed listener ran the framework callback") }

        assertEquals(1, listener.nonSdk.get())
        assertEquals(listOf("WPISNIK-NONSDK notification delivered after listener shutdown"), records)
    }

    @Test fun interruptedDrainRestoresPolicyWhenTheOutstandingCallbackExits() {
        val baseline = Any()
        val current = AtomicReference(Any())
        val captured = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val settled = CountDownLatch(1)
        val listener = GateVmListener(CheckLog {}) {
            current.set(baseline)
            if (finish.count == 0L) settled.countDown()
        }
        try {
            listener.execute {
                val saved = current.getAndSet(Any())
                captured.countDown()
                try {
                    finish.await(10, SECONDS)
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                    check(finish.await(5, SECONDS))
                } finally {
                    current.set(saved)
                }
            }
            assertTrue(captured.await(5, SECONDS))
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) { listener.close() }
            assertTrue(interrupted.await(5, SECONDS))
            assertSame(baseline, current.get())
            finish.countDown()
            assertTrue(settled.await(5, SECONDS))
            assertSame(baseline, current.get())
        } finally {
            Thread.interrupted()
            finish.countDown()
            listener.close()
        }
    }

    private fun checkPolicyRestoration(callbackFails: Boolean) {
        val baseline = Any()
        val gatePolicy = Any()
        val current = AtomicReference(gatePolicy)
        val captured = CountDownLatch(1)
        val restoreStarted = CountDownLatch(1)
        val counted = AtomicInteger()
        val failure = IllegalStateException("listener failed")
        val listener = GateVmListener(CheckLog {}) {
            current.set(baseline)
            restoreStarted.countDown()
        }
        try {
            listener.execute {
                // Model the framework wrapper that restores the policy it saw on entry.
                val saved = current.getAndSet(Any())
                captured.countDown()
                try {
                    check(restoreStarted.await(5, SECONDS))
                    counted.incrementAndGet()
                    if (callbackFails) throw failure
                } finally {
                    current.set(saved)
                }
            }
            assertTrue(captured.await(5, SECONDS))
            if (callbackFails) {
                assertSame(failure, assertThrows(IllegalStateException::class.java) { listener.close() })
            } else {
                listener.close()
            }
            listener.execute { counted.incrementAndGet() }
            assertEquals(1, counted.get())
            assertSame(baseline, current.get())
        } finally {
            listener.close()
        }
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
