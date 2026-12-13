package pl.rycerz.wpisnik.ui.composer

import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.OutboxActions
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.outbox.SendOutcome

/** The part of the outbox the composer uses. Every member blocks; the composer calls them only off the main thread. */
interface ComposerOutbox {
    fun missing(photos: List<DraftPhoto>): Set<String> = emptySet()
    fun saveDraft(id: String?, draft: PostDraft): String?
    fun send(id: String, draft: PostDraft): SendOutcome
    fun discard(id: String): Boolean
    fun draft(id: String): PostDraft?        // an Unfinished item's draft, from items.value
    fun place(site: Site, id: String?, draft: PostDraft, index: Int, cursor: Int): PostPhotos.Placed =
        PostPhotos.place(site.profile, draft, index, cursor)
}

fun OutboxActions.asComposerOutbox(): ComposerOutbox = object : ComposerOutbox {
    override fun missing(photos: List<DraftPhoto>) = this@asComposerOutbox.missingPhotos(photos)

    override fun saveDraft(id: String?, draft: PostDraft): String? = this@asComposerOutbox.saveDraft(id, draft)

    override fun send(id: String, draft: PostDraft): SendOutcome = this@asComposerOutbox.send(id, draft)

    override fun discard(id: String): Boolean = this@asComposerOutbox.discard(id)

    override fun place(site: Site, id: String?, draft: PostDraft, index: Int, cursor: Int) =
        this@asComposerOutbox.place(site, id, draft, index, cursor)

    override fun draft(id: String): PostDraft? =
        items.value.firstOrNull { it.id == id && it.state == OutboxState.Unfinished }?.draft
}
