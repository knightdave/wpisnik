package pl.rycerz.wpisnik.data

import java.io.File
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.CheckResult
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.GitTransfer
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.links
import pl.rycerz.wpisnik.core.git.localTree
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.core.site.Presets
import pl.rycerz.wpisnik.core.site.SiteLearn

/** Check again under the repository permit, including after any wait for consent. */
internal fun SiteStore.checkRequest(request: ChildRequest) {
    check(childFolders)
    val site = request.parent
    val current = load()
    if (current == null) check(stillStaged(generationDir(site), null))
    else check(current == site)
    val expected = request.module
    val live = mapping(site, expected.path)
    check(live.parentTip == expected.parentTip && live.pin == expected.pin && live.branch == expected.branch &&
        live.url == expected.url && live.destination(request.remote.url) == request.remote)
}

/** The site sign-in, even on the same host, can only be used through this explicit choice. */
internal fun SiteSetup.connectChild(
    request: ChildRequest, separate: Auth?, download: SetupDownload,
    confirmed: ConnectOutcome.FolderKey? = null, stage: (SetupStage) -> Unit = {},
): ConnectOutcome {
    if (!sites.childFolders || request.reuse != (separate == null)) return ConnectOutcome.Failed
    val access = try {
        when {
            separate != null -> separate
            request.useSavedAccess -> sites.childAuth(request.parent, checkNotNull(request.previous))
            else -> sites.parentAccess(request)
        }
    } catch (_: CredentialsUnreadable) {
        return ConnectOutcome.SignInUnreadable
    }
    return try {
        attempt(request.remote, access, request.branch, download, stage, saveAccess = false, child = request, confirmed = confirmed)
    } finally {
        if (separate == null) access.erase()
    }
}

internal fun ChildRequest.readPin(
    publisher: Publisher, checked: CheckResult, transfer: GitTransfer, dir: File, fingerprint: String?,
): ConnectOutcome {
    val bound = try {
        module.bind(remote, checked, branch)
    } catch (_: IllegalArgumentException) {
        return ConnectOutcome.MissingBranch
    }
    val tip = checkNotNull(publisher.syncedTip())
    check(publisher.syncedBranch() == bound.branch)
    if (remote.kind == RemoteAddress.Kind.SSH) checkNotNull(fingerprint)
    val entries = try {
        publisher.cachePin(bound, transfer)
        Publishers.localTree(repoDir(dir), remote.url, branch, module.pin).entries
    } catch (_: GitError.Unexpected) {
        return ConnectOutcome.PinUnavailable
    } catch (_: GitError.NoFilter) {
        return ConnectOutcome.PinUnavailable
    }
    val child = ChildRepository(module.path, module.url, module.branch, remote.url, branch, bound.branch,
        module.pin, tip, dir.name, "", fingerprint, fullTip = !checked.filterSupported)
    val files = entries.map { it.copy(path = "${child.path}/${it.path}") }
    val byPath = files.associateBy { it.path }
    val preset = Presets.all.first { it.generator == parent.profile.generator }
        .copy(postFolders = listOf("**"), preferredFolders = listOf(child.path))
    val profile = SiteLearn.learn(preset, files) { path ->
        byPath[path]?.let { publisher.readLocal(it, 1 shl 20) }
    }
    val counts = profile.folders.associate { it.path to PostFiles.of(files, it.path).size }
    val folders = sortedSetOf(child.path)
    for (file in files) folders.addFolders(file.path, child.path)
    return ConnectOutcome.Ready(remote, bound.branch, profile, counts, folders.toList(), dir.name,
        child = child, links = files.links())
}

/** Every folder on the way from [file] up to [root], up to the first one already here. */
internal fun MutableSet<String>.addFolders(file: String, root: String) {
    var folder = file.substringBeforeLast('/')
    while (folder != root && add(folder)) folder = folder.substringBeforeLast('/')
}
