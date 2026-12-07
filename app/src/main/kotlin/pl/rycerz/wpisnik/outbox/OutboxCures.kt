package pl.rycerz.wpisnik.outbox

/**
 * After the user fixed what the app needed (a key, sign-in, trust, the author): [OutboxActions.retry] for every item of
 * [OutboxActions.items] that holds a curable attention now (Decision 15). Waiting and sending items are not touched.
 * Blocks like [OutboxActions.retry]; call it off the main thread.
 */
fun OutboxActions.retryCured() {
    for (item in items.value) {
        val reason = (item.state as? OutboxState.NeedsAttention)?.reason ?: continue
        if (reason.isCurable()) retry(item.id)
    }
}

// Every reason is decided here, so a new one cannot be retried by accident.
private fun Attention.isCurable(): Boolean = when (this) {
    Attention.KeyNotOnServer, Attention.SignInRefused, Attention.ReadOnly, is Attention.KeyChanged,
    Attention.ServerNotTrusted, is Attention.Redirected, is Attention.PushRefused, is Attention.Stale,
    Attention.NoFilter, Attention.NotFound, Attention.KeyUnreadable, Attention.NoAuthor, Attention.Failed -> true
    is Attention.Uncertain, Attention.OtherDestination, Attention.DraftRuleChanged, Attention.NoFreeName,
    Attention.Damaged -> false
}
