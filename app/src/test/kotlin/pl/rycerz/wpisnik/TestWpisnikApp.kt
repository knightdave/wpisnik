package pl.rycerz.wpisnik

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.CheckResult
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.PublishResult
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.REGULAR_FILE
import pl.rycerz.wpisnik.core.git.SyncProgress
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.data.SiteSetup
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.outbox.OutboxScheduler
import pl.rycerz.wpisnik.outbox.SendRun
import java.time.Duration
import java.time.OffsetDateTime
import java.util.Collections
import javax.crypto.KeyGenerator

class TestWpisnikApp : WpisnikApp() {
    var beforeSettingsCommit: (() -> Boolean)? = null
    var beforeSettingsRead: (() -> Unit)? = null

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val prefs = super.getSharedPreferences(name, mode)
        if (name != "settings") return prefs
        return object : SharedPreferences by prefs {
            override fun getBoolean(key: String, defValue: Boolean): Boolean {
                beforeSettingsRead?.invoke()
                return prefs.getBoolean(key, defValue)
            }

            override fun edit(): SharedPreferences.Editor {
                val editor = prefs.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putBoolean(key: String, value: Boolean) = apply { editor.putBoolean(key, value) }
                    override fun putString(key: String, value: String?) = apply { editor.putString(key, value) }
                    override fun putInt(key: String, value: Int) = apply { editor.putInt(key, value) }
                    override fun commit() = beforeSettingsCommit?.invoke() != false && editor.commit()
                }
            }
        }
    }

    var beforeContainerCreation: (() -> Unit)? = null
    var setupFactory: ((AppContainer) -> SiteSetup)? = null
    var publisherFactory: ((AppContainer) -> Publisher?) = { OfflinePublisher }
    // Only the timer integration tests opt in to WorkManager.
    var useWorkManager = false
    val scheduler = RecordingScheduler()
    // Replaces the container's run of the sender when set.
    var runOutbox: ((AppContainer) -> SendRun)? = null
    // The container's online flow: no test registers a network callback.
    val online = MutableStateFlow(true)

    /** Waits until the work handed to the process scope so far has ended. */
    fun awaitProcessWork() = runBlocking {
        withTimeout(30_000) { processScope.coroutineContext.job.children.toList().joinAll() }
    }

    override fun createContainer(): AppContainer {
        beforeContainerCreation?.invoke()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val now = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
        return object : AppContainer(this, { key }, { now }) {
            override fun siteSetup(): SiteSetup = setupFactory?.invoke(this)
                ?: SiteSetup(siteStore, hostKeys) { _, _, _ -> OfflinePublisher }

            override fun openPublisher(): Publisher? = publisherFactory(this)

            override fun createOutboxScheduler(): OutboxScheduler =
                if (useWorkManager) super.createOutboxScheduler() else scheduler

            override fun createOnline(): StateFlow<Boolean> = this@TestWpisnikApp.online

            override fun runOutbox(): SendRun = this@TestWpisnikApp.runOutbox?.invoke(this) ?: super.runOutbox()
        }
    }
}

/** Records each call as "afterSend <delay>" or "onAppOpened"; [afterSend] answers [confirms] after [onAfterSend] ran. */
class RecordingScheduler : OutboxScheduler {
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile var confirms = true
    @Volatile var onAfterSend: (Duration) -> Unit = {}

    override fun afterSend(delay: Duration): Boolean {
        calls += "afterSend $delay"
        onAfterSend(delay)
        return confirms
    }

    override fun cancelTimer(): Boolean {
        calls += "cancelTimer"
        return confirms
    }

    override fun wake(delay: Duration, early: Boolean): Boolean {
        calls += "wake $delay $early"
        onAfterSend(delay)
        return confirms
    }

    override fun keepConnected(): Boolean {
        calls += "keepConnected"
        return confirms
    }

    override fun onAppOpened(): Boolean {
        calls += "onAppOpened"
        return confirms
    }
}

object OfflinePublisher : Publisher {
    override fun list(prefix: String) = emptyList<TreeEntry>()
    override fun read(path: String): ByteArray? = null
    override fun check(): Nothing = throw GitError.NoConnection(null)
    override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): Nothing = throw GitError.NoConnection(null)
    override fun fetch(paths: List<String>): Nothing = throw GitError.NoConnection(null)
    override fun publish(changes: List<Change>, author: Identity): Nothing = throw GitError.NoConnection(null)
    override fun close() = Unit
}

/** A synced site in memory. Any other call fails with its own name. */
internal open class FileSite(open val files: Map<String, String> = emptyMap()) : Publisher {
    override fun list(prefix: String) = files.filterKeys { it.startsWith(prefix) }.map { (path, text) ->
        TreeEntry(path, Publishers.blobId(text.encodeToByteArray()), REGULAR_FILE)
    }
    override fun read(path: String) = files[path]?.encodeToByteArray()
    override fun check(): CheckResult = error("unexpected call: check")
    override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): SyncResult = error("unexpected call: sync")
    override fun fetch(paths: List<String>): Map<String, ByteArray> = error("unexpected call: fetch")
    override fun publish(changes: List<Change>, author: Identity): PublishResult = error("unexpected call: publish")
    override fun close() = Unit
}

/** A run claims the one queued post [id] and stops it with [reason]. */
internal fun Outbox.stop(id: String, reason: Attention) {
    val run = beginRun()!!
    assertEquals(listOf(id), claim(run, 20, Long.MAX_VALUE).map { it.id })
    assertTrue(attention(run, id, reason, clearMark = false))
    endRun(run)
}

/** The thread that waits for a lock below [method] of the class whose name ends in [type]. */
internal fun blockedIn(type: String, method: String): Thread? = Thread.getAllStackTraces().entries.firstOrNull { (thread, frames) ->
    thread.state == Thread.State.BLOCKED && frames.any { it.className.endsWith(".$type") && it.methodName == method }
}?.key
