package pl.rycerz.wpisnik.data

import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.GitTransfer
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import pl.rycerz.wpisnik.core.git.MissingRemoteBranch
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.RemoteSpec
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.git.links
import pl.rycerz.wpisnik.core.git.localTree
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.core.site.SiteDetect
import pl.rycerz.wpisnik.core.site.SiteLearn
import pl.rycerz.wpisnik.core.site.SiteProfile
import java.io.File
import java.net.URI
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

sealed interface ConnectOutcome {
    data class Ready(
        val address: RemoteAddress,
        val branch: String,
        val profile: SiteProfile,
        val counts: Map<String, Int>,
        val mediaDirs: List<String>,
        val generation: String,
        val credentialId: String? = null,
        val replacesTip: String? = null,
        val links: List<String> = emptyList(),
        val child: ChildRepository? = null,
    ) : ConnectOutcome

    class FolderKey internal constructor(val request: ChildRequest, val challenge: HostKeyStore.Challenge) : ConnectOutcome {
        val saved = requireNotNull(request.previous?.fingerprint)
    }

    data class TrustNeeded(val challenge: HostKeyStore.Challenge) : ConnectOutcome
    data class KeyChanged(val challenge: HostKeyStore.Challenge) : ConnectOutcome {
        val pinned: HostKeyOffer? get() = (challenge.previous as HostKeyStore.Verdict.Changed).pinned
        val offered: HostKeyOffer get() = challenge.offered
    }

    data object KeyNotOnServer : ConnectOutcome
    data object SignInRefused : ConnectOutcome
    data object SignInUnreadable : ConnectOutcome
    data object ReadOnly : ConnectOutcome
    data object NoConnection : ConnectOutcome
    data object NotFound : ConnectOutcome
    data object SecureConnectionFailed : ConnectOutcome
    data object NoFilter : ConnectOutcome
    data object MissingBranch : ConnectOutcome
    data object OtherRepository : ConnectOutcome
    data object PinUnavailable : ConnectOutcome
    data class Redirected(val host: String?) : ConnectOutcome
    data object Failed : ConnectOutcome
}

// JGit wraps handshake failures. A later socket reset can also be an SSLException.
internal fun GitError.Unexpected.isTlsHandshakeFailure(): Boolean =
    generateSequence(cause) { it.cause }.take(16).any {
        it is SSLHandshakeException || it is SSLPeerUnverifiedException ||
            it is CertificateException || it is CertPathValidatorException
    }

private val redirectHostPattern = Regex("[a-z0-9.-]{1,253}")

/** A lower-cased DNS name or IPv4 address, never the redirect's user info, port, path or query. */
internal fun redirectHost(target: String): String? =
    runCatching { URI(target).host }.getOrNull()?.lowercase()?.takeIf(redirectHostPattern::matches)

enum class SetupStage { CONNECTING, READING }

/** One connection attempt. Only the screen that received this question can answer it. */
class SetupDownload internal constructor(
    private val ask: (SetupDownload, String) -> Unit,
    internal val progress: (Long) -> Unit,
) {
    internal val transfer = GitTransfer()
    private val answer = CompletableFuture<Boolean>()
    internal var discard: (() -> Unit)? = null
    internal var onConnectionFailure: ((GitError.NoConnection) -> Unit)? = null

    internal fun awaitApproval(branch: String) {
        transfer.ensureActive()
        ask(this, branch)
        check(answer.get())
        transfer.ensureActive()
    }

    internal fun approve() { answer.complete(true) }

    internal fun cancel() {
        transfer.cancel()
        answer.complete(false)
    }
}

open class SiteSetup(
    internal val sites: SiteStore,
    private val hostKeys: HostKeyStore,
    private val open: (File, RemoteSpec, HostKeyTrust) -> Publisher = Publishers::open,
) {
    /**
     * Call off the main thread. The caller adopts a current [ConnectOutcome.Ready] by saving its generation. A clear waits
     * for the active transfer. While the writer decides, no publisher or permit is held.
     * [stage] hears CONNECTING once the permit is held, before anything is allocated or contacted: a caller that was
     * cancelled while this attempt waited throws from it, and the attempt ends as Failed.
     */
    open fun connect(
        address: RemoteAddress,
        auth: Auth,
        branch: String? = null,
        download: SetupDownload? = null,
        stage: (SetupStage) -> Unit = {},
    ): ConnectOutcome = attempt(address, auth, branch, download, stage, saveAccess = auth is Auth.Password)

    /** The caller supplies only the normalized key returned by the importer. */
    internal fun connectWithKey(
        address: RemoteAddress,
        key: Auth.SshKey,
        branch: String?,
        download: SetupDownload? = null,
        stage: (SetupStage) -> Unit,
    ): ConnectOutcome = attempt(address, key, branch, download, stage, saveAccess = true)

    /** The same repository and branch at a new address. [keep] saves this sign-in for it. A slot belongs to one address. */
    internal open fun move(
        original: Site, address: RemoteAddress, auth: Auth, keep: Boolean, download: SetupDownload?,
        stage: (SetupStage) -> Unit,
    ): ConnectOutcome = attempt(address, auth, original.activeBranch, download, stage,
        saveAccess = keep, moved = original)

    /** This repair keeps the existing credential, requested branch and site settings. */
    internal fun rebuild(
        original: Site, auth: Auth, download: SetupDownload, stage: (SetupStage) -> Unit,
    ): ConnectOutcome {
        val address = RemoteAddress.parse(original.address) ?: return ConnectOutcome.Failed
        return attempt(address, auth, original.branch, download, stage, saveAccess = false, original)
    }

    @OptIn(ExperimentalPathApi::class)
    internal fun attempt(
        address: RemoteAddress,
        auth: Auth,
        branch: String?,
        download: SetupDownload?,
        stage: (SetupStage) -> Unit,
        saveAccess: Boolean,
        rebuild: Site? = null,
        child: ChildRequest? = null,
        confirmed: ConnectOutcome.FolderKey? = null,
        moved: Site? = null,
    ): ConnectOutcome {
        if ((auth is Auth.Password) != (address.kind == RemoteAddress.Kind.HTTPS)) return ConnectOutcome.Failed
        if (confirmed != null && confirmed.request !== child) return ConnectOutcome.Failed
        val trust = SetupTrust(hostKeys, child, confirmed)
        return try {
            var lease = sites.lease()
            try {
                if (child != null) {
                    check(address == child.remote && branch == child.branch && rebuild == null)
                    sites.checkRequest(child)
                }
                stage(SetupStage.CONNECTING)
                download?.transfer?.ensureActive()
                val previousTip = rebuild?.let(sites::savedTip)
                val dir = sites.newGeneration()
                val remote = RemoteSpec(address.url, branch, auth)

                fun read(publisher: Publisher, effective: String, checked: pl.rycerz.wpisnik.core.git.CheckResult): ConnectOutcome {
                    download?.transfer?.ensureActive()
                    stage(SetupStage.READING)
                    if (child != null) {
                        sites.checkRequest(child)
                        return child.readPin(publisher, checked, checkNotNull(download).transfer, dir, trust.fingerprint)
                    }
                    if (rebuild != null) {
                        val previous = PostCache(File(sites.generationDir(rebuild), "post-cache.json"))
                        val previews = previous.posts().mapNotNull { post -> post.thumbnail?.let { (post.path to post.blobId) to it } }.toMap()
                        val file = File(dir, "post-cache.json")
                        // The parent is staged. Reuse only the saved folder pins, after
                        // rechecking each mapping against that exact parent generation.
                        val view = if (rebuild.children.isEmpty()) publisher
                            else PinnedSite(sites, rebuild.copy(generation = dir.name), publisher)
                        try {
                            PostCache(file).update(view, rebuild.profile, previews)
                        } catch (moved: ChildChanged) {
                            if (rebuild.children.isEmpty()) throw moved
                            // Home can now inspect the new parent and ask to reconnect the
                            // folder. Keep the last complete list until its pin is confirmed.
                            previous.keepList(file)
                        }
                        check(file.isFile)
                        return ConnectOutcome.Ready(address, effective, rebuild.profile, emptyMap(), emptyList(),
                            dir.name, rebuild.credentialId, previousTip)
                    }
                    val entries = publisher.list("")
                    val preset = SiteDetect.detect(entries.mapTo(mutableSetOf()) { it.path })
                    val profile = SiteLearn.learn(preset, entries, publisher::read)
                    val scan = scanFolders(entries, profile)
                    return ConnectOutcome.Ready(address, effective, profile, scan.counts, scan.mediaDirs, dir.name,
                        links = scan.links)
                }

                fun connect(): ConnectOutcome {
                    val effective = open(repoDir(dir), remote, trust).use { publisher ->
                        val first = if (download == null) publisher.check() else publisher.check(download.transfer)
                        if (!first.canPush) return ConnectOutcome.ReadOnly
                        val target = branch ?: first.headBranch
                        if (rebuild != null) check(target == rebuild.activeBranch)
                        if (child != null && target !in first.branches) return ConnectOutcome.MissingBranch
                        if (first.filterSupported) return read(publisher, target, first)
                        val approved = child?.previous
                        if (approved?.fullTip == true && approved.branch == target && download != null) {
                            publisher.sync(download.transfer, target, allowFullTip = true) { download.progress(it.receivedBytes) }
                            return read(publisher, target, first)
                        }
                        target
                    }
                    if (download == null) return ConnectOutcome.NoFilter
                    val original = rebuild ?: sites.load()
                    lease.release()
                    download.awaitApproval(effective)
                    lease = sites.lease()
                    download.transfer.ensureActive()
                    check(sites.stillStaged(dir, original))
                    if (rebuild != null) check(sites.savedTip(rebuild) == previousTip)
                    if (child != null) sites.checkRequest(child)
                    return open(repoDir(dir), remote, trust).use { publisher ->
                        val next = publisher.check(download.transfer)
                        if (!next.canPush) return ConnectOutcome.ReadOnly
                        check((branch ?: next.headBranch) == effective)
                        if (!next.filterSupported) {
                            publisher.sync(download.transfer, effective, allowFullTip = true) {
                                download.progress(it.receivedBytes)
                            }
                        }
                        read(publisher, effective, next)
                    }
                }

                var keepGeneration = false
                try {
                    val ready = connect()
                    if (ready !is ConnectOutcome.Ready) return ready
                    if (moved != null) {
                        // Only the newest commit is on the phone, so compare names. A moved repository keeps most posts
                        // even after newer commits. Another blog has its own, even one made from the same template.
                        val old = sites.generationDir(moved)
                        val known = PostCache(File(old, "post-cache.json")).posts().map { it.path }
                            .ifEmpty { Publishers.localTree(repoDir(old), moved.address, moved.branch).entries.map { it.path } }
                        val now = Publishers.localTree(repoDir(dir), address.url, branch).entries.mapTo(HashSet()) { it.path }
                        if (known.count { it in now } * 2 < known.size) return ConnectOutcome.OtherRepository
                    }
                    download?.transfer?.ensureActive()
                    val answer = when {
                        child != null -> {
                            sites.checkRequest(child)
                            val stored = sites.stageChild(child.parent, checkNotNull(ready.child), auth)
                            ready.copy(child = stored, credentialId = stored.credentialId)
                        }
                        saveAccess -> ready.copy(credentialId = sites.stage(address, auth))
                        else -> ready
                    }
                    if (download != null) download.discard = { sites.discardStaged(answer) }
                    // Only first setup uses the staged scan. A repair goes straight to the
                    // guarded settings update after closing the publisher.
                    if (child == null && rebuild == null && sites.recordIsAbsent()) sites.rememberPlainStage(answer)
                    keepGeneration = true
                    answer
                } finally {
                    // Retain a ready cache only after the publisher has closed. Path deletion does not follow symlinks.
                    if (!keepGeneration) dir.toPath().deleteRecursively()
                }
            } finally {
                lease.release()
            }
        } catch (error: GitError) {
            if ((child != null || branch != null) && error.cause is MissingRemoteBranch) return ConnectOutcome.MissingBranch
            if (error is GitError.NoConnection) download?.onConnectionFailure?.invoke(error)
            runCatching { outcomeFor(error, address.kind, trust) }.getOrDefault(ConnectOutcome.Failed)
        } catch (_: Throwable) {
            ConnectOutcome.Failed
        }
    }

    private fun outcomeFor(error: GitError, kind: RemoteAddress.Kind, trust: SetupTrust): ConnectOutcome = when (error) {
        is GitError.HostKeyRejected -> trust.rejectedKey(error.offer)
        is GitError.AuthRefused -> when (kind) {
            RemoteAddress.Kind.SSH -> ConnectOutcome.KeyNotOnServer
            RemoteAddress.Kind.HTTPS -> ConnectOutcome.SignInRefused
        }
        is GitError.NoConnection -> ConnectOutcome.NoConnection
        is GitError.NoSuchRepository -> ConnectOutcome.NotFound
        is GitError.NoFilter -> ConnectOutcome.NoFilter
        is GitError.Redirected -> ConnectOutcome.Redirected(redirectHost(error.target))
        is GitError.Unexpected -> if (error.isTlsHandshakeFailure()) ConnectOutcome.SecureConnectionFailed else ConnectOutcome.Failed
        is GitError.NotLocal, is GitError.PushRefused -> ConnectOutcome.Failed
    }
}

/** Retain only the observation made through this connect attempt's callback. */
private class SetupTrust(
    private val hostKeys: HostKeyStore,
    private val child: ChildRequest?,
    private val confirmed: ConnectOutcome.FolderKey?,
) : HostKeyTrust {
    private var folder: ConnectOutcome.FolderKey? = null
    private var connected = false
    private var rejected: HostKeyStore.Challenge? = null
    @Volatile var fingerprint: String? = child?.previous?.fingerprint
        private set

    override fun accept(offer: HostKeyOffer): Boolean = synchronized(hostKeys) {
        val approved = confirmed != null && confirmed.challenge == hostKeys.trustedSighting(offer)
        val accepted = hostKeys.accept(offer)
        folder = null
        if (accepted) {
            if (fingerprint != null && fingerprint != offer.fingerprint) {
                // A second connection during this check must use the first connection's key too.
                if (connected || child == null) return false
                if (!approved) {
                    folder = hostKeys.trustedSighting(offer)?.let { ConnectOutcome.FolderKey(child, it) }
                    return false
                }
            }
            connected = true
            fingerprint = offer.fingerprint
        }
        rejected = if (accepted) null else hostKeys.challenge(offer)
        accepted
    }

    fun rejectedKey(offer: HostKeyOffer): ConnectOutcome = synchronized(hostKeys) {
        folder?.let {
            return@synchronized if (it.challenge == hostKeys.trustedSighting(offer)) it else ConnectOutcome.Failed
        }
        val challenge = rejected ?: return@synchronized ConnectOutcome.Failed
        if (challenge.offered != offer || hostKeys.challenge(offer) != challenge ||
            hostKeys.verdict(offer) != challenge.previous
        ) return@synchronized ConnectOutcome.Failed
        when (challenge.previous) {
            HostKeyStore.Verdict.Unknown -> ConnectOutcome.TrustNeeded(challenge)
            is HostKeyStore.Verdict.Changed -> ConnectOutcome.KeyChanged(challenge)
            HostKeyStore.Verdict.Trusted -> ConnectOutcome.Failed
        }
    }
}

/**
 * Reopen the cached repository with its requested branch, not the last resolved HEAD. Waits, never on the main thread, for the
 * site's one repository permit, then throws [SiteStore.StaleGeneration], releasing the permit and creating nothing, unless
 * the stored site still matches. Takes ownership of [auth] and erases it on failure or close.
 */
fun SiteStore.open(
    site: Site,
    auth: Auth,
    trust: HostKeyTrust,
    open: (File, RemoteSpec, HostKeyTrust) -> Publisher = Publishers::open,
): Publisher = leased(site, auth, trust, open, includeFolders = true)

/** Publishing checks the owners of the affected paths. An unrelated folder may need a new pin. */
internal fun SiteStore.openParent(
    site: Site,
    auth: Auth,
    trust: HostKeyTrust,
    open: (File, RemoteSpec, HostKeyTrust) -> Publisher,
): Publisher = leased(site, auth, trust, open, includeFolders = false)

private fun SiteStore.leased(
    site: Site,
    auth: Auth,
    trust: HostKeyTrust,
    open: (File, RemoteSpec, HostKeyTrust) -> Publisher,
    includeFolders: Boolean,
): Publisher {
    var held: SiteStore.Lease? = null
    try {
        held = lease(site)
        val publisher = open(repoDir(generationDir(site)), RemoteSpec(site.address, site.branch, auth), trust)
        val view = if (!includeFolders || site.children.isEmpty()) publisher else PinnedSite(this, site, publisher)
        return LeasedPublisher(view, held, auth, site.activeBranch)
    } catch (error: Throwable) {
        auth.erase()
        held?.release()
        throw error
    }
}

/** Only a checked lease on the saved repository can reuse a previous full-tip approval. */
internal fun Publisher.syncSaved() = sync(allowFullTip = this is LeasedPublisher && approved())

/** Delegates every member. Closing releases the permit exactly once, also when the inner close throws. */
private class LeasedPublisher(
    private val inner: Publisher,
    private val lease: SiteStore.Lease,
    private val auth: Auth,
    private val branch: String?,
) : Publisher by inner {
    private val closed = AtomicBoolean(false)

    fun approved() = branch != null && inner.hasFullTipConsent(branch)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            inner.close()
        } finally {
            auth.erase()
            lease.release()
        }
    }
}

internal fun repoDir(generation: File): File = File(generation, "repo")

/** What "Where posts go" needs from the local repository: post counts per folder and the photo folder choices. */
internal data class FolderScan(val counts: Map<String, Int>, val mediaDirs: List<String>, val links: List<String> = emptyList())

/** Overlapping folders each count their own files. */
internal fun scanFolders(entries: List<TreeEntry>, profile: SiteProfile) = FolderScan(
    counts = profile.folders.associate { it.path to PostFiles.of(entries, it.path).size },
    mediaDirs = mediaDirs(entries),
    links = entries.links(),
)

/** Every directory directly under public/ or static/ that appears in the tree. */
private fun mediaDirs(entries: List<TreeEntry>): List<String> = entries.asSequence().mapNotNull { entry ->
    val parts = entry.path.split('/', limit = 3)
    if (parts.size == 3 && (parts[0] == "public" || parts[0] == "static")) "${parts[0]}/${parts[1]}" else null
}.distinct().sorted().toList()
