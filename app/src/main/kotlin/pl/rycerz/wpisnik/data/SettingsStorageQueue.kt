package pl.rycerz.wpisnik.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/** Work already submitted belongs to the application, including when a Settings entry is popped. */
internal class SettingsStorageQueue(io: CoroutineDispatcher = Dispatchers.IO) {
    private val worker = CoroutineScope(SupervisorJob() + io)
    private var tail: Deferred<*>? = null

    @Synchronized
    fun <T> submit(operation: () -> T): Deferred<T> {
        val previous = tail
        return worker.async {
            previous?.join()
            operation()
        }.also { tail = it }
    }

    /** Wait for work submitted up to this point without tying it to the caller's lifetime. */
    suspend fun awaitPending() {
        val pending = synchronized(this) { tail }
        pending?.join()
    }
}
