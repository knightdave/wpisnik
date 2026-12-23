package pl.rycerz.wpisnik.ui.composer

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.AppContainer
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.data.PostChanged
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.childFor
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.outbox.Revision

private inline fun <T> readOrNull(read: () -> T): T? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: GitError) {
    null
} catch (_: IOException) {
    null
} catch (_: IllegalStateException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: SecurityException) {
    null
}

internal enum class OpenNotice { Reading, Unavailable, Changed, Pending }

/** Reuse the editor's exact object reads. A card never contacts a URL from Markdown. */
internal suspend fun AppContainer.cardPreview(site: Site, post: PostMeta, download: Boolean): ImageBitmap? = readOrNull {
    photoInputs.postPreview(post, download = download, read = { entry ->
        readOrNull {
            val address = site.childFor(entry.path)?.address ?: site.address
            if (download && canLoadPreview(address)) {
                // A completed fetch can refuse an oversized blob. Network errors throw instead.
                postReader.image(site, entry).also { if (it == null) photoInputs.rejectPreview(entry) }
            } else {
                postReader.localImage(site, entry)
            }
        }
    }, whileCurrent = { save -> postReader.whileCurrent(site, save) })
}

/** Keep Home usable while a missing post is fetched. A late result cannot push a second editor. */
internal class OpenPost(private val container: AppContainer) : ViewModel() {
    var notice by mutableStateOf<OpenNotice?>(null)
        private set
    private var reading: Job? = null
    private var last: PostMeta? = null

    fun clear() {
        reading?.cancel()
        reading = null
        last = null
        notice = null
    }

    fun retry(site: Site, show: (String?, String) -> Unit) {
        last?.let { open(site, it, show) }
    }

    fun open(site: Site, row: PostMeta, show: (String?, String) -> Unit) {
        if (reading?.isActive == true) return
        last = row
        notice = OpenNotice.Reading
        reading = viewModelScope.launch {
            var failure = OpenNotice.Unavailable
            val selected = withContext(Dispatchers.IO) {
                readOrNull {
                    val destination = Destination(site.repository, site.branch ?: site.resolvedBranch ?: return@readOrNull null)
                    val box = container.outbox
                    val id = box.editId(destination, row.path)
                    if (id == null && box.reservedForCopy(destination, row.path)) {
                        failure = OpenNotice.Pending
                        return@readOrNull null
                    }
                    if (id != null) {
                        if (box.items.value.none { it.id == id && it.state == OutboxState.Unfinished }) {
                            failure = OpenNotice.Pending
                            return@readOrNull null
                        }
                        val key = box.editRevision(id) ?: return@readOrNull null
                        id to key
                    } else {
                        try {
                            val revision = container.postReader.open(site, row.path, row.blobId)
                            if (box.reservedForCopy(destination, row.path)) {
                                failure = OpenNotice.Pending
                                null
                            } else null to revision
                        } catch (_: PostChanged) {
                            failure = OpenNotice.Changed
                            null
                        }
                    }
                }
            }
            notice = if (selected == null) failure else null
            if (selected != null) show(selected.first, selected.second)
        }
    }
}

internal class EditorSource(
    val tags: List<String>,
    val outbox: ComposerOutbox,
    val site: Site,
    val base: Revision?,
    private val openedPath: String = base?.post?.entry?.path ?: site.profile.defaultFolder,
) {
    val ahead = site.aheadFolders(openedPath)
}

internal fun Site.aheadFolders(folder: String): List<String> = children.filter { child ->
    child.tip != child.pin && (child.contains(folder) || child.contains(profile.media.folder))
}.map { it.path }

/** Load the same immutable base for a site tap, an unfinished update, Undo and a restored camera trip. */
internal class EditorEntry(
    private val container: AppContainer,
    private val id: String?,
    private val revision: String?,
) : ViewModel() {
    var nextDraft: String? = null
    var source by mutableStateOf<EditorSource?>(null)
        private set
    var failed by mutableStateOf(false)
        private set

    private val images = mutableMapOf<Int, StateFlow<OriginalImage>>()
    private val decoding = Mutex()

    init { load() }

    fun load() {
        failed = false
        viewModelScope.launch {
            source = withContext(Dispatchers.IO) {
                readOrNull {
                    val site = container.siteStore.load() ?: return@readOrNull null
                    val tags = container.postCache(site).posts().flatMap { it.tags }
                    val box = container.outbox
                    val key = revision ?: id?.let(box::editRevision)
                    if (key == null) {
                        val draft = id?.let { target -> box.items.value.firstOrNull { it.id == target }?.draft }
                        val folder = draft?.takeUnless { it.awaitingSetup }?.folder ?: site.profile.defaultFolder
                        EditorSource(tags, container.outboxActions.asComposerOutbox(), site, null, folder)
                    } else {
                        val base = box.revisions.open(key) ?: return@readOrNull null
                        if (base.destination.address != site.repository ||
                            base.destination.branch != (site.branch ?: site.resolvedBranch)) return@readOrNull null
                        if (id != null && box.loadEdit(id) == null) return@readOrNull null
                        EditorSource(tags, container.outboxActions.editComposer(box, key, base), site, base)
                    }
                }
            }
            failed = source == null
        }
    }

    /** Load on demand. Share a read across rotation, stop listening if its tile leaves the editor. */
    fun image(index: Int): StateFlow<OriginalImage> = images.getOrPut(index) {
        val editor = requireNotNull(source)
        val base = requireNotNull(editor.base)
        val photo = base.post.photos[index]
        originalImages(container.online) {
            decoding.withLock {
                readOrNull {
                    container.postReader.photo(editor.site, base, photo.path)?.let(container.photoInputs::originalPreview)
                }
            }
        }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OriginalImage.Loading)
    }
}

/** One immutable photo per editor entry. A hidden tile stops waiting for a network,
 * but keeps a successful decode even after its last subscriber has left. */
internal fun originalImages(online: StateFlow<Boolean>, read: suspend () -> ImageBitmap?): Flow<OriginalImage> {
    var ready: OriginalImage.Ready? = null
    return flow {
        ready?.let {
            emit(it)
            return@flow
        }
        while (true) {
            val startedOnline = online.value
            emit(OriginalImage.Loading)
            val image = read()
            if (image != null) {
                val result = OriginalImage.Ready(image)
                ready = result
                emit(result)
                return@flow
            }
            emit(OriginalImage.Unavailable)
            if (startedOnline) online.first { !it }
            online.first { it }
        }
    }
}
