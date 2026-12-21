package pl.rycerz.wpisnik.core.git

import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

/** One setup attempt, shared by its successive check and sync calls. */
class GitTransfer {
    @Volatile var cancelled = false
        private set
    private val pending = mutableListOf<() -> Unit>()

    fun ensureActive() {
        if (cancelled) throw CancellationException("Git transfer cancelled")
    }

    /** Safe to call from the screen. A network close may itself block. */
    fun cancel() {
        val actions = synchronized(this) {
            if (cancelled) return
            cancelled = true
            pending.toList().also { pending.clear() }
        }
        if (actions.isNotEmpty()) thread(isDaemon = true, name = "wpisnik-disconnect") {
            actions.forEach { action -> runCatching { action() } }
        }
    }

    /** Called on the acquiring thread. Cancellation may have won during acquisition. */
    internal fun onCancel(unblockReader: Boolean = false, close: () -> Unit) {
        synchronized(this) {
            if (!cancelled) {
                if (unblockReader) pending.add(0, close) else pending.add(close)
                return
            }
        }
        try {
            close()
        } finally {
            ensureActive()
        }
    }

    @Synchronized internal fun finishedCall() = pending.clear()
}
