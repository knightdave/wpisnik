package pl.rycerz.wpisnik.ui.setup

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.data.ChildRequest
import pl.rycerz.wpisnik.data.connectChild
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.CredentialStore
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.SetupDownload
import pl.rycerz.wpisnik.data.SetupStage
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteSetup
import pl.rycerz.wpisnik.data.erase
import pl.rycerz.wpisnik.data.failedLocally
import pl.rycerz.wpisnik.ui.LocalAccess
import java.io.IOException

/** Lives only in this setup entry, never in navigation state or a saved-state handle. */
class SiteSignIn {
    val user = TextFieldState()
    val password = TextFieldState()

    val invalidUser: Boolean get() = user.text.any { it == ':' || it.isISOControl() }
    val invalidSecret: Boolean get() = password.text.any { it.isISOControl() }
    val complete: Boolean get() = user.text.isNotBlank() && !invalidUser && password.text.isNotEmpty() && !invalidSecret

    internal fun access(): Auth.Password {
        val secret = password.text
        return Auth.Password(user.text.toString(), CharArray(secret.length) { secret[it] })
    }

    internal fun clear() {
        user.clearText()
        password.clearText()
        user.undoState.clearHistory()
        password.undoState.clearHistory()
    }
}

data class Download(
    val attempt: SetupDownload,
    val branch: String? = null,
    val received: Long? = null,
)

data class AddSiteState(
    val address: String = "",
    val parsed: RemoteAddress? = null,
    val repair: Boolean = false,
    val savedAddress: String? = null,
    val addressLocked: Boolean = false,
    val reuseAccess: Boolean = false,
    val folder: String? = null,
    val branch: String? = null,
    val publicKey: String? = null,
    val keyUnreadable: Boolean = false,
    val usesImportedKey: Boolean = false,
    val keyPrompt: KeyPrompt? = null,
    val busy: SetupStage? = null,
    val download: Download? = null,
    val outcome: ConnectOutcome? = null,
    val signIn: SiteSignIn? = if (!reuseAccess && parsed?.kind == RemoteAddress.Kind.HTTPS) SiteSignIn() else null,
) {
    /** The writer typed a new address for a connected site. */
    val moving: Boolean get() = savedAddress != null && parsed != null && parsed.url != savedAddress

    val canConnect: Boolean get() = busy == null && keyPrompt == null && (reuseAccess || when (parsed?.kind) {
        RemoteAddress.Kind.HTTPS -> signIn?.complete == true
        RemoteAddress.Kind.SSH -> publicKey != null
        null -> false
    })

    val canRepairAccess: Boolean get() = reuseAccess && busy == null && when (outcome) {
        ConnectOutcome.SignInRefused, ConnectOutcome.SignInUnreadable, ConnectOutcome.KeyNotOnServer,
        ConnectOutcome.ReadOnly -> true
        ConnectOutcome.NotFound, ConnectOutcome.Failed -> folder != null
        else -> false
    }

    val canRetryKey: Boolean get() = !reuseAccess && parsed?.kind == RemoteAddress.Kind.SSH &&
        publicKey == null && !keyUnreadable && outcome == ConnectOutcome.Failed

    // The edit buffer may contain a pasted password or token which the parser refused.
    override fun toString(): String = "AddSiteState(address=<${address.length} chars>, " +
        "kind=${parsed?.kind}, repair=$repair, hasPublicKey=${publicKey != null}, " +
        "keyUnreadable=$keyUnreadable, busy=$busy, outcome=${outcome?.javaClass?.simpleName})"
}

/** All event methods and state transitions run on Main. The credential store and transport run on [io]. */
class AddSiteViewModel(
    private val credentials: CredentialStore,
    private val hostKeys: HostKeyStore,
    private val setup: () -> SiteSetup,
    private val onReady: (ConnectOutcome.Ready) -> Unit,
    private val repairSite: Site? = null,
    private val repaired: suspend (ready: ConnectOutcome.Ready, base: String) -> Boolean = { _, _ -> false },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val child: ChildRequest? = null,
    private val reuseAccess: Boolean = child?.reuse == true,
    private val needsLocalAccess: () -> Boolean = { false },
) : ViewModel() {
    internal val localAccess = LocalAccess(needsLocalAccess)
    private val _state = MutableStateFlow(
        AddSiteState(
            address = child?.remote?.url ?: repairSite?.address.orEmpty(),
            parsed = child?.remote ?: repairSite?.let { RemoteAddress.parse(it.address) },
            folder = child?.module?.path,
            branch = child?.branch,
            repair = repairSite != null,
            savedAddress = repairSite?.address,
            // A connected folder's own address and sign-in depend on its site's address.
            addressLocked = child != null || reuseAccess || repairSite?.children.orEmpty().isNotEmpty(),
            reuseAccess = reuseAccess,
            usesImportedKey = repairSite?.credentialId != null &&
                RemoteAddress.parse(repairSite.address)?.kind == RemoteAddress.Kind.SSH,
        ),
    )
    val state: StateFlow<AddSiteState> = _state.asStateFlow()

    private val keySite = repairSite?.takeIf { RemoteAddress.parse(it.address)?.kind == RemoteAddress.Kind.SSH }
    private var request = 0L
    private var attempt: Job? = null
    private var keyOperation: Job? = null
    internal val keyImport = KeyImport(viewModelScope, io,
        show = { _state.value = _state.value.copy(keyPrompt = it) },
        selected = { _state.value = _state.value.copy(publicKey = it, keyUnreadable = false, outcome = null) },
    )

    fun importKey() {
        val current = _state.value
        if (current.parsed?.kind != RemoteAddress.Kind.SSH || current.busy != null ||
            keyOperation?.isActive == true || current.keyPrompt != null) return
        _state.value = current.copy(outcome = null)
        keyImport.begin()
    }

    init {
        require(child == null || repairSite == null && reuseAccess == child.reuse)
        if (reuseAccess) startAttempt()
        else if (_state.value.parsed?.kind == RemoteAddress.Kind.SSH) loadKey()
    }

    fun onAddress(text: String) {
        val current = _state.value
        if (current.addressLocked || text == current.address) return
        val parsed = RemoteAddress.parse(text)
        val ssh = parsed?.kind == RemoteAddress.Kind.SSH
        request++
        localAccess.dismiss()
        current.download?.attempt?.cancel()
        attempt?.cancel()
        current.signIn?.clear()
        val reload = keyImport.hasKey
        keyImport.clear()
        _state.value = current.copy(
            keyPrompt = null,
            download = null,
            signIn = if (parsed?.kind == RemoteAddress.Kind.HTTPS) SiteSignIn() else null,
            address = text,
            parsed = parsed,
            publicKey = current.publicKey.takeIf { ssh && !reload },
            keyUnreadable = ssh && current.keyUnreadable,
            busy = null,
            outcome = null,
        )
        if (ssh && _state.value.publicKey == null && !current.keyUnreadable) loadKey()
    }

    override fun onCleared() {
        _state.value.download?.attempt?.cancel()
        _state.value.signIn?.clear()
        keyImport.clear()
    }

    fun newKey() {
        if (!_state.value.keyUnreadable || _state.value.keyPrompt != null) return
        if (keySite?.credentialId == null) loadKey(replace = true)
    }

    fun retryKey() {
        if (_state.value.canRetryKey) loadKey()
    }

    private fun loadKey(replace: Boolean = false) {
        if (keyOperation?.isActive == true) return
        keyOperation = viewModelScope.launch {
            if (child != null) {
                try {
                    keyImport.generate()
                } catch (_: Exception) {
                    ensureActive()
                    _state.value = _state.value.copy(outcome = ConnectOutcome.Failed)
                }
                return@launch
            }
            val result = withContext(io) {
                try {
                    val key = when {
                        keySite?.credentialId != null -> (credentials.sshKey(keySite) as? CredentialStore.KeyRead.Present)
                            ?.key ?: throw CredentialsUnreadable()
                        replace -> credentials.newSshKey()
                        else -> credentials.ensureSshKey()
                    }
                    KeyLoad.Available(key.publicLine).also { key.privateKey.fill(0) }
                } catch (_: CredentialsUnreadable) {
                    KeyLoad.Unreadable
                } catch (_: IOException) {
                    KeyLoad.Failed
                }
            }
            val current = _state.value
            if (current.parsed?.kind != RemoteAddress.Kind.SSH) return@launch
            _state.value = when (result) {
                is KeyLoad.Available -> current.copy(publicKey = result.line, keyUnreadable = false, outcome = null)
                KeyLoad.Unreadable -> current.copy(publicKey = null, keyUnreadable = true, outcome = null)
                KeyLoad.Failed -> current.copy(publicKey = null, outcome = ConnectOutcome.Failed)
            }
        }
    }

    fun connect() = startAttempt()

    fun approveDownload(shown: Download) {
        val current = _state.value
        if (current.download !== shown || shown.branch == null || shown.received != null) return
        _state.value = current.copy(download = shown.copy(received = 0))
        shown.attempt.approve()
    }

    fun cancelDownload(shown: Download) {
        val current = _state.value
        if (current.download?.attempt !== shown.attempt) return
        request++
        shown.attempt.cancel()
        attempt?.cancel()
        _state.value = current.copy(busy = null, download = null)
    }

    fun trust(shown: HostKeyStore.Challenge) {
        val current = _state.value
        if (current.repair && !current.moving && shown.previous != HostKeyStore.Verdict.Unknown) return
        val offered = when (val outcome = current.outcome) {
            is ConnectOutcome.TrustNeeded -> outcome.challenge
            is ConnectOutcome.FolderKey -> outcome.challenge
            is ConnectOutcome.KeyChanged -> outcome.challenge
            else -> null
        }
        // Do not approve a callback from a dismissed dialog or a different address. The store
        // separately checks whether the still-displayed sighting is current at the time of pinning.
        if (offered == shown) startAttempt(shown)
    }

    fun dismissTrust() {
        val current = _state.value
        if (current.outcome is ConnectOutcome.TrustNeeded || current.outcome is ConnectOutcome.FolderKey)
            _state.value = current.copy(outcome = null)
    }

    suspend fun reconcileHostKey(awaitSettings: suspend () -> Unit) {
        if (repairSite == null) return
        val shown = _state.value.outcome as? ConnectOutcome.KeyChanged ?: return
        awaitSettings()
        val resolved = withContext(io) { hostKeys.verdict(shown.offered) == HostKeyStore.Verdict.Trusted }
        val current = _state.value
        if (resolved && current.outcome === shown) _state.value = current.copy(outcome = null)
    }

    private fun startAttempt(shown: HostKeyStore.Challenge? = null) {
        val current = _state.value
        val address = current.parsed ?: return
        if (!current.canConnect) return
        if (shown != null && (address.kind != RemoteAddress.Kind.SSH ||
                shown.offered.host != address.host || shown.offered.port != address.port)) return
        val before = request
        if (localAccess.before(address) {
                if (before == request && _state.value === current) startAttempt(shown)
            }) return
        val password = current.signIn?.access()
        val imported = keyImport.copyKey()

        val id = ++request
        val transfer = SetupDownload(
            ask = { pending, branch ->
                viewModelScope.launch {
                    val latest = _state.value
                    if (latest.download?.attempt === pending) {
                        _state.value = latest.copy(download = Download(pending, branch))
                    } else pending.cancel()
                }
            },
            progress = { bytes ->
                viewModelScope.launch {
                    val latest = _state.value
                    val active = latest.download
                    if (id == request && active?.received != null && bytes > active.received) {
                        _state.value = latest.copy(download = active.copy(received = bytes))
                    }
                }
            },
        )
        _state.value = current.copy(busy = SetupStage.CONNECTING, download = Download(transfer), outcome = null)
        attempt = viewModelScope.launch {
            try {
                connect(current, address, shown, id, transfer, password, imported)
            } finally {
                // withContext can discard a finished result when its caller is cancelled.
                transfer.discard?.let { withContext(NonCancellable + io) { it() } }
            }
        }.also { job ->
            job.invokeOnCompletion {
                password?.secret?.fill('\u0000')
                imported?.fill(0)
            }
        }
    }

    private suspend fun connect(
        current: AddSiteState, address: RemoteAddress, shown: HostKeyStore.Challenge?, id: Long,
        transfer: SetupDownload, password: Auth.Password?, imported: ByteArray?,
    ) = kotlinx.coroutines.coroutineScope {
        val attemptScope = this
        var localFailure = false
        transfer.onConnectionFailure = { error ->
            localFailure = attemptScope.isActive && needsLocalAccess() && address.failedLocally(error)
        }
        val result = withContext(io) {
            val folderKey = (current.outcome as? ConnectOutcome.FolderKey)?.takeIf { it.challenge == shown }
            if (shown != null && folderKey == null && hostKeys.pin(shown) == HostKeyStore.PinResult.WRITE_FAILED) {
                return@withContext Attempt.Answer(ConnectOutcome.Failed)
            }
            // SiteSetup isolates each attempt in its own generation. A previous host may
            // still be unwinding when the next address starts its connection.
            ensureActive()
            val report: (SetupStage) -> Unit = { stage ->
                // An attempt cancelled while it waited for the site's repository ends before it connects.
                attemptScope.ensureActive()
                attemptScope.launch {
                    val latest = _state.value
                    if (id == request && latest.busy == SetupStage.CONNECTING && stage == SetupStage.READING) {
                        _state.value = latest.copy(busy = SetupStage.READING, download = null)
                    }
                }
            }
            when {
                child != null -> {
                    val separate = password ?: imported?.let { Auth.SshKey(it) }
                    Attempt.Answer(setup().connectChild(child, separate, transfer, folderKey, report))
                }
                reuseAccess -> {
                    val site = checkNotNull(repairSite)
                    val auth = try {
                        credentials.auth(site)
                    } catch (_: CredentialsUnreadable) {
                        return@withContext Attempt.Answer(ConnectOutcome.SignInUnreadable)
                    }
                    try {
                        Attempt.Answer(setup().rebuild(site, auth, transfer, report))
                    } finally {
                        auth.erase()
                    }
                }
                current.moving && (password != null || imported != null) -> Attempt.Answer(setup().move(
                    checkNotNull(repairSite), address, password ?: Auth.SshKey(checkNotNull(imported)),
                    keep = true, transfer, report))
                password != null -> Attempt.Answer(setup().connect(address, password, repairSite?.branch, transfer, report))
                imported != null -> Attempt.Answer(
                    setup().connectWithKey(address, Auth.SshKey(imported), repairSite?.branch, transfer, report),
                )
                else -> connectWithShownKey(address, checkNotNull(current.publicKey), current.moving, transfer, report)
            }
        }
        ensureActive()
        if (id != request) return@coroutineScope
        val latest = _state.value.copy(busy = null, download = null)
        when (result) {
            Attempt.KeyUnreadable -> _state.value = latest.copy(publicKey = null, keyUnreadable = true)
            is Attempt.DifferentClientKey -> _state.value = latest.copy(publicKey = result.line)
            is Attempt.Answer -> {
                val answer = result.outcome
                if (answer is ConnectOutcome.Ready) {
                    if (answer.address != address || (child != null) != (answer.child != null) || ((password != null || imported != null) && answer.credentialId == null)) {
                        _state.value = latest.copy(outcome = ConnectOutcome.Failed)
                        return@coroutineScope
                    }
                    if (repairSite == null) {
                        latest.signIn?.clear()
                        _state.value = latest
                        onReady(answer)
                        transfer.discard = null
                    } else {
                        _state.value = latest.copy(busy = SetupStage.READING)
                        val saved = repaired(answer, repairSite.generation)
                        ensureActive()
                        if (saved) latest.signIn?.clear()
                        _state.value = if (saved) latest else latest.copy(outcome = ConnectOutcome.Failed)
                    }
                } else {
                    _state.value = latest.copy(outcome = answer)
                    if (localFailure && needsLocalAccess()) {
                        localAccess.offer { if (id == request) startAttempt() }
                    }
                }
            }
        }
    }

    private fun connectWithShownKey(
        address: RemoteAddress, line: String, moving: Boolean, transfer: SetupDownload, stage: (SetupStage) -> Unit,
    ): Attempt {
        val read = credentials.sshKey(keySite) as? CredentialStore.KeyRead.Present ?: return Attempt.KeyUnreadable
        val key = read.key
        return try {
            // Do not authenticate with a silently replaced identity. Show it and wait for Connect.
            if (key.publicLine != line) Attempt.DifferentClientKey(key.publicLine)
            else if (moving) Attempt.Answer(
                setup().move(checkNotNull(repairSite), address, Auth.SshKey(key.privateKey), keep = repairSite.credentialId != null,
                    transfer, stage))
            else {
                val answer = setup().connect(address, Auth.SshKey(key.privateKey), repairSite?.branch, transfer, stage)
                val savedId = repairSite?.credentialId
                Attempt.Answer(if (answer is ConnectOutcome.Ready && savedId != null) answer.copy(credentialId = savedId) else answer)
            }
        } catch (_: IOException) {
            Attempt.Answer(ConnectOutcome.Failed)
        } finally {
            key.privateKey.fill(0)
        }
    }

    private sealed interface KeyLoad {
        data class Available(val line: String) : KeyLoad
        data object Unreadable : KeyLoad
        data object Failed : KeyLoad
    }

    private sealed interface Attempt {
        data class Answer(val outcome: ConnectOutcome) : Attempt
        data class DifferentClientKey(val line: String) : Attempt
        data object KeyUnreadable : Attempt
    }
}
