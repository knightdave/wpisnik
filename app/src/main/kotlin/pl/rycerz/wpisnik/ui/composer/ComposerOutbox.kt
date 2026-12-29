package pl.rycerz.wpisnik.ui.composer

import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.OpenedPost
import pl.rycerz.wpisnik.core.post.PictureSpot
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostEdit
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.outbox.Revision
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.OutboxActions
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.outbox.SendOutcome
import java.time.OffsetDateTime

/** The part of the outbox the composer uses. Every member blocks; the composer calls them only off the main thread. */
interface ComposerOutbox {
    val opened: OpenedPost? get() = null
    fun savedEdit(id: String): PostEdit? = null
    fun saveEdit(id: String?, edit: PostEdit): String? = null
    fun canDraftIn(site: Site, folder: String, withPhotos: Boolean): Boolean = true
    fun missing(photos: List<DraftPhoto>): Set<String> = emptySet()
    fun saveDraft(id: String?, draft: PostDraft): String?
    fun send(id: String, draft: PostDraft, dueAt: OffsetDateTime? = null): SendOutcome
    fun discard(id: String): Boolean
    fun draft(id: String): PostDraft?        // an Unfinished item's draft, from items.value
    fun place(site: Site, id: String?, draft: PostDraft, indices: List<Int>, spot: PictureSpot): PostPhotos.Placed =
        PostPhotos.place(site.profile, draft, indices, spot)
}

fun OutboxActions.asComposerOutbox(): ComposerOutbox = object : ComposerOutbox {
    override fun canDraftIn(site: Site, folder: String, withPhotos: Boolean) =
        this@asComposerOutbox.canDraftIn(site, folder, withPhotos)

    override fun missing(photos: List<DraftPhoto>) = this@asComposerOutbox.missingPhotos(photos)

    override fun saveDraft(id: String?, draft: PostDraft): String? = this@asComposerOutbox.saveDraft(id, draft)

    override fun send(id: String, draft: PostDraft, dueAt: OffsetDateTime?): SendOutcome =
        this@asComposerOutbox.send(id, draft, dueAt)

    override fun discard(id: String): Boolean = this@asComposerOutbox.discard(id)

    override fun place(site: Site, id: String?, draft: PostDraft, indices: List<Int>, spot: PictureSpot) =
        this@asComposerOutbox.place(site, id, draft, indices, spot)

    override fun draft(id: String): PostDraft? =
        items.value.firstOrNull { it.id == id && it.state == OutboxState.Unfinished }?.draft
}

/** One opened source stays paired with its immutable base, including while offline. */
internal fun OutboxActions.editComposer(box: Outbox, key: String, base: Revision): ComposerOutbox =
    object : ComposerOutbox by asComposerOutbox() {
        override val opened = base.post
        override fun canDraftIn(site: Site, folder: String, withPhotos: Boolean) =
            this@editComposer.canDraftIn(site, folder, withPhotos, base.profile.media.folder)
        override fun savedEdit(id: String): PostEdit? =
            if (box.editRevision(id) == key && draft(id) != null) box.loadEdit(id) else null

        override fun saveEdit(id: String?, edit: PostEdit) = box.saveEdit(id, key, edit)
        override fun send(id: String, draft: PostDraft, dueAt: OffsetDateTime?) =
            if (dueAt == null) sendEdit(id) else SendOutcome.InvalidTime
    }
