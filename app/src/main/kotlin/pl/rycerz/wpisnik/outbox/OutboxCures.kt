package pl.rycerz.wpisnik.outbox

/**
 * After the user fixed what the app needed (a key, sign-in, trust, the author): [OutboxActions.retry] for every item of
 * [OutboxActions.items] that holds a curable attention (Decision 15), checked again right before its retry. Waiting
 * and sending items are not touched. Blocks like [OutboxActions.retry]; call it off the main thread.
 */
fun OutboxActions.retryCured() {
    for (id in items.value.filter { it.holdsCurableAttention() }.map { it.id }) {
        // Each retry waits for WorkManager, so an item may have changed meanwhile: look again just before.
        if (items.value.firstOrNull { it.id == id }?.holdsCurableAttention() == true) retry(id)
    }
}

private fun OutboxItem.holdsCurableAttention(): Boolean =
    (state as? OutboxState.NeedsAttention)?.reason?.isCurable() == true

// Every reason is decided here, so a new one cannot be retried by accident.
private fun Attention.isCurable(): Boolean = when (this) {
    Attention.KeyNotOnServer, Attention.SignInRefused, Attention.ReadOnly, is Attention.KeyChanged,
    Attention.ServerNotTrusted, is Attention.Redirected, is Attention.PushRefused, is Attention.Stale,
    Attention.NoFilter, Attention.NotFound, Attention.KeyUnreadable, Attention.NoAuthor, Attention.Failed -> true
    is Attention.Uncertain, Attention.OtherDestination, Attention.DraftRuleChanged, Attention.NoFreeName,
    Attention.Damaged -> false
}
