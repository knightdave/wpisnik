package pl.rycerz.wpisnik.outbox

import kotlin.coroutines.cancellation.CancellationException

/**
 * After the user fixed what the app needed (a key, sign-in, trust, the author): [OutboxActions.retry] for every item of
 * [OutboxActions.items] that holds a curable attention (Decision 15), with the reason seen right before its retry, so a
 * cause that changed after that is not cleared. Waiting and sending items are not touched. Blocks like
 * [OutboxActions.retry]; call it off the main thread.
 */
fun OutboxActions.retryCured() = eachCured { id, reason -> retry(id, reason) }

/** A new cache can clear only the matching destination's download holds. */
internal fun OutboxActions.retryDownload(destination: Destination, row: String? = null) {
    eachCured(onlyFolder = row) { id, reason ->
        if (reason == Attention.NoFilter && items.value.firstOrNull { it.id == id }?.queued?.destination == destination) {
            retry(id, reason)
        }
    }
}

/**
 * A successful sign-in repair also downloaded the site, with approval if the server required it. Once the site has [moved],
 * nothing the old server answered counts any more.
 */
internal fun OutboxActions.retryAccess(destination: Destination, moved: Boolean = false) {
    eachCured { id, reason ->
        val item = items.value.firstOrNull { it.id == id } ?: return@eachCured
        if (item.queued?.destination == destination && when (reason) {
                Attention.KeyNotOnServer, Attention.SignInRefused, Attention.ReadOnly, is Attention.KeyChanged,
                Attention.ServerNotTrusted, Attention.KeyUnreadable, Attention.NotFound, Attention.NoFilter -> true
                is Attention.Redirected, is Attention.PushRefused, Attention.Failed -> moved
                else -> false
            }) retry(id, reason)
    }
}

/**
 * [retry] for every item that holds a curable attention, with that attention as seen right before. An unexpected error
 * in one item does not keep the others from theirs; it is thrown after them (see [forEachThenThrow]).
 */
internal inline fun OutboxActions.eachCured(onlyFolder: String? = null, retry: (id: String, reason: Attention) -> Unit) {
    val rows = items.value
    val isolated = rows.any { it.id == onlyFolder && it.queued?.folders != null }
    rows.filter { item ->
        val eligible = if (isolated) item.id == onlyFolder else item.queued?.folders == null
        eligible && item.curedReason() != null
    }.map { it.id }.forEachThenThrow { id ->
        // Each retry waits for WorkManager, so an item may have changed meanwhile: look again just before.
        val reason = items.value.firstOrNull { it.id == id }?.curedReason() ?: return@forEachThenThrow
        retry(id, reason)
    }
}

/**
 * [action] for every element in order. An exception from one element does not keep the rest from theirs: the first is
 * thrown after the last element, any later ones added to it as suppressed. Cancellation is thrown at once, carrying the
 * failure recorded before it (as suppressed), so that failure is not lost.
 */
internal inline fun <T> Iterable<T>.forEachThenThrow(action: (T) -> Unit) {
    var failure: Exception? = null
    for (each in this) {
        try {
            action(each)
        } catch (e: CancellationException) {
            failure?.let { e.addSuppressed(it) }
            throw e
        } catch (e: Exception) {
            val first = failure
            if (first == null) failure = e else first.addSuppressed(e)
        }
    }
    failure?.let { throw it }
}

/** The attention a fix may have cured (Decision 15), or null when the item holds none. */
internal fun OutboxItem.curedReason(): Attention? =
    (state as? OutboxState.NeedsAttention)?.reason?.takeIf { it.isCurable() }

// Every reason is decided here, so a new one cannot be retried by accident.
private fun Attention.isCurable(): Boolean = when (this) {
    Attention.KeyNotOnServer, Attention.SignInRefused, Attention.ReadOnly, is Attention.KeyChanged,
    Attention.ServerNotTrusted, is Attention.Redirected, is Attention.PushRefused,
    Attention.NoFilter, Attention.NotFound, Attention.KeyUnreadable, Attention.NoAuthor, Attention.Failed -> true
    is Attention.Stale -> !photo && !existing
    is Attention.Uncertain, Attention.OtherDestination, Attention.DraftRuleChanged, Attention.NoFreeName,
    is Attention.PhotoUpload, Attention.Damaged -> false
}
