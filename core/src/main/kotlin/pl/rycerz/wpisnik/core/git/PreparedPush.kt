package pl.rycerz.wpisnik.core.git

import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicBoolean

/** The builder uses the same identity and instant, including the offset, for author and committer. */
data class PreparedCommit(
    val parent: String,
    val id: String,
    val author: Identity,
    val time: OffsetDateTime,
    val message: String,
    val writes: List<TreeEntry>,
    val deletes: List<String>,
)

/** Store the plan before calling push. A new attempt must prepare against a freshly checked tip. */
sealed interface Preparation {
    class Stopped(val result: PublishResult) : Preparation

    class Ready(val commits: List<PreparedCommit>, private val send: () -> PublishResult) : Preparation {
        private val used = AtomicBoolean()

        fun push(): PublishResult {
            check(used.compareAndSet(false, true)) { "This push has already been attempted" }
            return send()
        }
    }
}
