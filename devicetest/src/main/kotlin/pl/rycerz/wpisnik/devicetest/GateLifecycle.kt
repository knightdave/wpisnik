package pl.rycerz.wpisnik.devicetest

/** Owns admission and the display transcript for the one phase allowed in this process. */
internal class GateLifecycle(
    val ownerId: String,
    private val postRefresh: (() -> Unit) -> Unit,
    private val emit: (String) -> Unit,
    private val tailLimit: Int = 128 * 1024,
) {
    enum class Admission { START, REATTACH, REFUSE_WARM, REFUSE_RESTORE }

    private enum class State { FRESH, OWNED, SPENT }
    private var state = State.FRESH
    private var view: ((String) -> Unit)? = null
    private val transcript = ArrayDeque<String>()
    private var start: String? = null
    private var tailSize = 0
    private var truncated = false
    private var refreshPending = false

    init {
        require(tailLimit > 0)
    }

    // Admission and view attachment are main-thread only. Neither trusts a launch extra.
    fun onCreate(restoring: Boolean, savedOwnerId: String?): Admission {
        if (restoring) {
            if (state == State.OWNED && savedOwnerId == ownerId) return Admission.REATTACH
            if (state == State.FRESH) state = State.SPENT
            return Admission.REFUSE_RESTORE
        }
        if (state != State.FRESH) return Admission.REFUSE_WARM
        state = State.OWNED
        return Admission.START
    }

    fun onNewIntent(): Admission {
        if (state == State.FRESH) state = State.SPENT
        return Admission.REFUSE_WARM
    }

    fun attach(render: (String) -> Unit) {
        view = render
        render(synchronized(transcript) { snapshot() })
    }

    fun detach(render: (String) -> Unit) {
        if (view === render) view = null
    }

    // Multiple producers can write. Logcat and the transcript see the same order. postRefresh
    // must enqueue on the view thread (never run inline); the message holds no view callback.
    fun line(line: String): Unit = synchronized(transcript) {
        emit(line)
        if (start == null) {
            start = line // Always the short, sanitized START record.
        } else {
            val kept = line.take(tailLimit - 1)
            transcript.addLast(kept)
            tailSize += kept.length + 1
            if (kept.length != line.length) truncated = true
            while (tailSize > tailLimit) {
                tailSize -= transcript.removeFirst().length + 1
                truncated = true
            }
        }
        if (!refreshPending) {
            refreshPending = true
            postRefresh(::refresh)
        }
    }

    private fun refresh() {
        val render = view
        val text = synchronized(transcript) {
            refreshPending = false
            if (render == null) null else snapshot()
        }
        if (text != null) render?.invoke(text)
    }

    // Caller holds the transcript lock; view callbacks are invoked outside that lock.
    private fun snapshot() = buildString {
        start?.let { appendLine(it) }
        if (truncated) appendLine("[Display truncated; see logcat for the full phase]")
        transcript.forEach { appendLine(it) }
    }
}
