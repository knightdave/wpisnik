package pl.rycerz.wpisnik.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.site.folder
import pl.rycerz.wpisnik.data.AppPrefs
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.SettingsStorageQueue
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.PhotoAccess
import pl.rycerz.wpisnik.data.SiteStore

enum class SettingsPreference { StartFormatted, Language, DynamicColor, PhotoSize, PhotoCount }

enum class AuthorSaveStatus { Editing, Saving, Failed }

data class AuthorEdit(
    val id: Long,
    val initial: Identity?,
    val status: AuthorSaveStatus = AuthorSaveStatus.Editing,
)

data class PendingSwitch(val value: Boolean, val id: Long)

data class SettingsState(
    val siteName: String,
    val host: String,
    val connection: RemoteAddress.Kind?,
    val listedFolders: Int,
    val keyChanged: HostKeyStore.Mismatch?,
    val startFormatted: Boolean,
    val languages: List<String>,
    val defaultLanguage: String?,
    val author: Identity?,
    val dynamicColor: Boolean,
    val photoSize: Int,
    val photoCount: Int,
    val keyChallenge: HostKeyStore.Challenge? = null,
    val trustFailed: Boolean = false,
    val photos: PhotoAccess? = null,
    val forgetFailed: Boolean = false,
    val folderPhotos: Map<String, PhotoAccess> = emptyMap(),
    val failedFolder: String? = null,
    val preferenceFailures: Set<SettingsPreference> = emptySet(),
    val authorEdit: AuthorEdit? = null,
    val pendingSwitches: Map<SettingsPreference, PendingSwitch> = emptyMap(),
) {
    val shownStartFormatted get() = pendingSwitches[SettingsPreference.StartFormatted]?.value ?: startFormatted
    val shownDynamicColor get() = pendingSwitches[SettingsPreference.DynamicColor]?.value ?: dynamicColor
}

internal class SettingsViewModel(
    private val prefs: AppPrefs,
    private val sites: SiteStore,
    private val hostKeys: HostKeyStore,
    private val storage: SettingsStorageQueue,
    // Blocking: retries what a fixed cause held (retryCured). Run on [background], the process's io scope, which outlives
    // this screen, and never inside the storage queue, whose later writes do not wait for it.
    private val cure: () -> Unit,
    private val background: CoroutineScope,
    private val siteName: (Site) -> String,
) : ViewModel() {
    private val _state = MutableStateFlow<SettingsState?>(null)
    val state: StateFlow<SettingsState?> = _state.asStateFlow()

    // UI actions allocate identifiers on Main. The storage worker only compares them.
    private var nextRequestId = 0L

    private val _siteUnavailable = MutableStateFlow(false)
    val siteUnavailable = _siteUnavailable.asStateFlow()

    init {
        viewModelScope.launch {
            // The first emission also performs the initial read, with no subscription gap.
            hostKeys.changes.collect {
                storage.submit { refreshState(requireSite = _state.value == null) }.await()
            }
        }
    }

    fun reload() {
        storage.submit { refreshState(requireSite = true) }
    }

    fun forgetPhotos(shown: PhotoAccess, folder: String? = null) {
        storage.submit {
            val saved = sites.forgetPhotos(shown, folder)
            refreshState(requireSite = true)
            if (!saved) _state.update { current ->
                if (folder == null) current?.copy(forgetFailed = current.photos != null)
                else current?.copy(failedFolder = folder.takeIf { it in current.folderPhotos })
            }
        }
    }

    fun toggleStartFormatted() =
        togglePreference(SettingsPreference.StartFormatted, SettingsState::shownStartFormatted, prefs::setStartFormatted)

    fun setDefaultLanguage(code: String?) = setPreference(SettingsPreference.Language) { prefs.setDefaultLanguage(code) }

    fun openAuthor() {
        val id = nextRequestId++
        _state.update { current ->
            if (current != null && current.authorEdit == null) {
                current.copy(authorEdit = AuthorEdit(id, current.author))
            } else current
        }
    }

    fun cancelAuthor(id: Long) {
        _state.update { current ->
            if (current?.authorEdit?.id == id) current.copy(authorEdit = null) else current
        }
    }

    fun saveAuthor(id: Long, name: String, email: String) {
        val author = Identity(name.trim(), email.trim())
        if (author.name.isBlank() || '@' !in author.email) return
        val edit = _state.value?.authorEdit ?: return
        if (edit.id != id || edit.status == AuthorSaveStatus.Saving) return
        _state.update { it?.copy(authorEdit = edit.copy(status = AuthorSaveStatus.Saving)) }
        storage.submit {
            val saved = sites.update { it.copy(author = author) }
            _state.update { current ->
                current?.copy(
                    author = if (saved) author else current.author,
                    authorEdit = current.authorEdit?.let {
                        when {
                            it.id != id -> it
                            saved -> null
                            else -> it.copy(status = AuthorSaveStatus.Failed)
                        }
                    },
                )
            }
            // Posts that waited for an author go out again.
            if (saved) handCure()
        }
    }

    // Hands the cure to the process: the answer of the write or the pin, and the queue's next work, do not wait for it.
    // What it throws is not caught here; the scope's own handling reports it.
    private fun handCure() {
        background.launch { cure() }
    }

    fun toggleDynamicColor() =
        togglePreference(SettingsPreference.DynamicColor, SettingsState::shownDynamicColor, prefs::setDynamicColor)

    fun setPhotoSize(px: Int) = setPreference(SettingsPreference.PhotoSize) { prefs.setPhotoSize(px) }
    fun setPhotoCount(count: Int) = setPreference(SettingsPreference.PhotoCount) { prefs.setPhotoCount(count) }

    fun trustNewKey(shown: HostKeyStore.Challenge) = storage.submit {
        val result = hostKeys.pin(shown)
        refreshState(failedTrust = shown.offered.takeIf { result == HostKeyStore.PinResult.WRITE_FAILED })
        // Posts the changed key stopped go out again, once the new key is trusted.
        if (result == HostKeyStore.PinResult.PINNED) handCure()
        result
    }

    private fun togglePreference(
        preference: SettingsPreference,
        shown: (SettingsState) -> Boolean,
        write: (Boolean) -> Boolean,
    ) {
        val id = nextRequestId++
        // Read the latest intent even if two presses arrive before Compose redraws.
        val pending = _state.updateAndGet { current ->
            current?.copy(
                pendingSwitches = current.pendingSwitches + (preference to PendingSwitch(!shown(current), id)),
                preferenceFailures = current.preferenceFailures - preference,
            )
        }?.pendingSwitches?.getValue(preference) ?: return
        setPreference(preference, pending) { write(pending.value) }
    }

    private fun setPreference(
        preference: SettingsPreference,
        pending: PendingSwitch? = null,
        write: () -> Boolean,
    ) {
        storage.submit {
            val saved = write()
            _state.update { current ->
                val superseded = pending != null && current?.pendingSwitches?.get(preference) != pending
                current?.copy(
                    startFormatted = prefs.startFormatted.value,
                    defaultLanguage = prefs.defaultLanguage.value?.takeIf { it in current.languages },
                    dynamicColor = prefs.dynamicColor.value,
                    photoSize = prefs.photoSize.value,
                    photoCount = prefs.photoCount.value,
                    preferenceFailures = when {
                        superseded -> current.preferenceFailures
                        saved -> current.preferenceFailures - preference
                        else -> current.preferenceFailures + preference
                    },
                    pendingSwitches = if (superseded) current.pendingSwitches else current.pendingSwitches - preference,
                )
            }
        }
    }

    // All reads and publications run in the same queue as the writes. No reload can apply
    // an older snapshot over a save that finished while the reader was suspended.
    private fun refreshState(
        requireSite: Boolean = false,
        failedTrust: HostKeyOffer? = null,
    ) {
        val site = sites.load()
        if (site == null) {
            if (requireSite) _siteUnavailable.value = true
            return
        }
        val remote = RemoteAddress.parse(site.address)
        val (mismatch, challenge) = synchronized(hostKeys) {
            val change = remote?.takeIf { it.kind == RemoteAddress.Kind.SSH }
                ?.let { hostKeys.mismatch(it.host, it.port) }
                ?.takeUnless { hostKeys.verdict(it.offered) == HostKeyStore.Verdict.Unknown }
            val shown = change?.let {
                hostKeys.challenge(it.offered)?.takeIf { seen -> seen.previous == HostKeyStore.Verdict.Changed(it.pinned) }
            }
            change to shown
        }
        val profile = site.profile
        val languages = profile.folder(profile.defaultFolder)?.languages.orEmpty()
        _state.update { current ->
            SettingsState(
                siteName = siteName(site),
                host = remote?.host.orEmpty(),
                connection = remote?.kind,
                listedFolders = profile.folders.count { it.listed },
                keyChanged = mismatch,
                startFormatted = prefs.startFormatted.value,
                languages = languages,
                defaultLanguage = prefs.defaultLanguage.value?.takeIf { it in languages },
                author = site.author,
                dynamicColor = prefs.dynamicColor.value,
                photoSize = prefs.photoSize.value,
                photoCount = prefs.photoCount.value,
                keyChallenge = challenge,
                photos = site.photoAccess?.takeIf { it.origins().isNotEmpty() },
                folderPhotos = site.folderPhotos.filterValues { it.origins().isNotEmpty() }.toSortedMap(),
                failedFolder = current?.failedFolder?.takeIf { site.folderPhotos[it] == current.folderPhotos[it] },
                forgetFailed = current?.forgetFailed == true && current.photos == site.photoAccess,
                trustFailed = mismatch != null && (mismatch.offered == failedTrust ||
                    (current?.trustFailed == true && current.keyChanged == mismatch)),
                preferenceFailures = current?.preferenceFailures.orEmpty(),
                authorEdit = current?.authorEdit,
                pendingSwitches = current?.pendingSwitches.orEmpty(),
            )
        }
        _siteUnavailable.value = false
    }
}
