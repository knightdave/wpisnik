package pl.rycerz.wpisnik.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.LfsFailure
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.LfsTarget
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.localTip
import pl.rycerz.wpisnik.core.site.SiteProfile
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitResult.CONTINUE
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import pl.rycerz.wpisnik.outbox.Destination

const val SITE_DIR = "sites/main"

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Site(
    val address: String,
    val branch: String?, // Requested branch. Null uses the remote's default.
    val profile: SiteProfile,
    val author: Identity? = null,
    val resolvedBranch: String? = null, // The branch pinned when the site was connected.
    val generation: String = "0",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val credentialId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val photoAccess: PhotoAccess? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val rebuiltBytes: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val children: List<ChildRepository> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val folderPhotos: Map<String, PhotoAccess> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val movedFrom: String? = null, // The first address, once the repository has moved.
) {
    /** Names the repository in posts and edits saved on the phone. Connect to [address]; compare with this. */
    val repository: String get() = movedFrom ?: address

    /** The requested branch, else the one found when the site was connected. */
    val activeBranch: String? get() = branch ?: resolvedBranch

    /** Where posts on this phone go. Null until the branch is known. */
    val destination: Destination? get() = activeBranch?.let { Destination(repository, it) }

    /** Keep the branch the posts go to. The new server can have another default. */
    fun movedTo(url: String): Site = if (url == address) this else
        copy(address = url, movedFrom = repository.takeIf { it != url }, branch = activeBranch)
}

/** The address to show for saved work: where its repository is now, if it belongs to this site. */
internal fun Site?.addressOf(repository: String): String = if (this?.repository == repository) address else repository

/**
 * Share one store per site among concurrent callers. One user of the site's repository at a time: [open] holds the store's one
 * permit until its publisher closes, and writes that retire a generation wait for it. The permit is taken before the store's
 * lock, never while holding it, and never on the main thread.
 */
class SiteStore internal constructor(
    private val dir: File,
    // Told after a generation is retired: the previous one on adoption, or null for every generation on clear.
    private val retired: (String?) -> Unit,
    // How the record's bytes are read. Tests make a read fail here.
    private val readRecord: (Path) -> ByteArray = Files::readAllBytes,
    private val credentials: CredentialStore? = null,
    internal val childFolders: Boolean = false,
) {
    constructor(dir: File) : this(dir, {})

    class StaleGeneration : IllegalStateException("the site's repository generation changed")

    private val presence = MutableStateFlow(false)
    val hasSite = presence.asStateFlow()

    private val record = File(dir, "site.json")
    private val generations = File(dir, "gen")

    // Not owned by a thread: a publisher may be closed on another thread than the one that opened it.
    private val permit = Semaphore(1, true)
    private val lifetime = ReentrantReadWriteLock(true)

    // Under the store's lock: how many clears ran, and how many had run when this process allocated each generation.
    // A competing lease can refresh or send even if its final tip is unchanged.
    @get:Synchronized
    internal var revision = 0L
        private set
    private var clears = 0L
    private val allocatedAt = HashMap<String, Long>()

    // Until adoption only setup owns this generation. Reuse its scan for the first settings write.
    private val plainStages = mutableMapOf<String, Pair<String, String>>()

    @Synchronized
    internal fun rememberPlainStage(ready: ConnectOutcome.Ready) {
        if (ready.child == null && ready.links.isEmpty() && ready.replacesTip == null &&
            allocatedAt[ready.generation] == clears) plainStages[ready.generation] = ready.address.url to ready.branch
    }

    private fun Site.validChildren(): Boolean {
        if (children.isEmpty()) return folderPhotos.isEmpty()
        if (!childFolders || children.map { it.path }.distinct().size != children.size) return false
        val slots = mutableSetOf(credentialId, photoAccess?.credentialId)
        if (folderPhotos.any { (path, access) ->
                children.none { it.path == path && it.generation == access.connection } ||
                    access.credentialId?.let { !credentialIdPattern.matches(it) || !slots.add(it) } == true
            }) return false
        val dirs = mutableSetOf(generation)
        return children.all { child ->
            generationId.matches(child.generation) && child.generation != "0" && dirs.add(child.generation) &&
                credentialIdPattern.matches(child.credentialId) && slots.add(child.credentialId) &&
                child.path.isNotEmpty() && children.none { it !== child && it.contains(child.path) } &&
                child.branch.isNotBlank() && (child.requestedBranch == null || child.requestedBranch == child.branch) &&
                RemoteAddress.parse(child.address)?.let { remote ->
                    remote.url == child.address && (remote.kind == RemoteAddress.Kind.SSH) == (child.fingerprint != null)
                } == true
        }
    }

    @Synchronized
    fun load(): Site? = try {
        val path = record.toPath()
        if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            val text = readRecord(path).decodeToString(throwOnInvalidSequence = true)
            siteJson.decodeFromString<Site>(text).takeIf {
                generationId.matches(it.generation) && (it.credentialId == null || credentialIdPattern.matches(it.credentialId)) &&
                    it.validChildren()
            }
        } else null
    } catch (_: SerializationException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    fun save(site: Site): Boolean {
        synchronized(this) {
            // A record that exists and cannot be read fails the write at once. Waiting could stall a caller that holds the
            // permit, and writing over it could retire a generation in use.
            val previous = load() ?: return recordIsAbsent() && write(site, null)
            if (previous.generation == site.generation) return write(site, previous)
        }
        // Retiring a generation waits until nobody uses its repository.
        return withPermit {
            synchronized(this) {
                val previous = load() ?: return recordIsAbsent() && write(site, null)
                write(site, previous)
            }
        }
    }

    /** A folder may have been removed or reconnected since the settings screen opened. */
    private fun Site.retainedPhotoAccess(previous: Site?): Map<String, PhotoAccess> =
        previous?.folderPhotos.orEmpty().filter { (path, access) ->
            children.any { it.path == path && it.generation == access.connection }
        }

    /**
     * Under the store's lock. [previous] is the record the caller checked, null when none exists; its generation is deleted
     * when the write replaces it, so a caller passes another generation than [site]'s only while it holds the permit.
     */
    private fun write(
        site: Site, previous: Site?, rebuiltBytes: Long? = null,
        commit: (() -> Boolean) -> Boolean = { it() },
        foldersChecked: Boolean = false,
        grants: Map<String, PhotoAccess> = site.retainedPhotoAccess(previous),
        photos: PhotoAccess? = previous?.photoAccess?.takeIf {
            site.generation == previous.generation && site.address == previous.address &&
                site.branch == previous.branch && site.resolvedBranch == previous.resolvedBranch
        },
    ): Boolean {
        if (!generationId.matches(site.generation) || RemoteAddress.parse(site.address) == null || !site.copy(folderPhotos = grants).validChildren()) return false
        if (site.children != previous?.children.orEmpty() && !foldersChecked) return false
        if (!foldersChecked && previous?.profile != site.profile) {
            val scanned = previous == null && site.branch == null &&
                plainStages[site.generation] == (site.address to site.resolvedBranch)
            val sameFolders = previous != null && previous.generation == site.generation &&
                site.children.isEmpty() && site.profile.destinations() == previous.profile.destinations()
            if (!scanned && !sameFolders && !canChoose(site)) return false
        }
        if (site.children.isNotEmpty() && previous != null &&
            (previous.address != site.address || previous.branch != site.branch ||
                previous.resolvedBranch != site.resolvedBranch)) return false
        if (site.generation != previous?.generation && clearedSinceAllocation(site.generation)) return false
        // A repair switches both references at once. A settings write cannot replace or detach a secret.
        if (previous?.credentialId != null && site.credentialId == null) return false
        if (site.generation == previous?.generation && site.credentialId != previous.credentialId) return false
        if (site.credentialId != null && (site.credentialId != previous?.credentialId || site.address != previous.address)) {
            try {
                (credentials ?: return false).auth(site).erase()
            } catch (_: CredentialsUnreadable) {
                return false
            }
        }
        val written = try {
            val next = if (previous != null && previous.generation != site.generation)
                site.copy(rebuiltBytes = rebuiltBytes) else site
            val bytes = siteJson.encodeToString(next.copy(photoAccess = photos, folderPhotos = grants)).encodeToByteArray(throwOnInvalidSequence = true)
            Files.createDirectories(dir.toPath())
            commit { atomicWrite(record, bytes) }
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (written) {
            plainStages.remove(site.generation)
            revision++
            presence.value = true
            if (foldersChecked) for (child in previous?.children.orEmpty()) {
                if (site.children.none { it.generation == child.generation } && isGenerationRootDirectory()) {
                    deleteTree(File(generations, child.generation).toPath())
                }
                if (site.children.none { it.credentialId == child.credentialId }) credentials?.retire(child.credentialId)
            }
            for ((path, access) in previous?.folderPhotos.orEmpty()) {
                access.credentialId?.takeUnless { it == grants[path]?.credentialId }?.let { credentials?.retire(it) }
            }
            previous?.photoAccess?.credentialId?.takeUnless { it == photos?.credentialId || it == site.credentialId }
                ?.let { credentials?.retire(it) }
        }
        if (written && previous != null && previous.generation != site.generation) {
            // A cleanup failure cannot undo the write. Startup sweeps any orphan.
            if (isGenerationRootDirectory()) deleteTree(generationDir(previous).toPath())
            if (previous.credentialId != null && previous.credentialId != site.credentialId) credentials?.retire(previous.credentialId)
            retired(previous.generation)
        }
        return written
    }

    /** Reuse the same origin and endpoint rules with the folder's own address and access slot. */
    private fun Site.photoOwner(child: ChildRepository?): Site {
        if (child == null) return this
        require(child in children)
        return copy(address = child.address, branch = child.branch, resolvedBranch = child.branch,
            generation = child.generation, credentialId = null, photoAccess = folderPhotos[child.path])
    }

    private fun writePhotos(current: Site, folder: String?, access: PhotoAccess?,
        commit: (() -> Boolean) -> Boolean = { it() }): Boolean {
        if (folder == null) return write(current, current, commit = commit, photos = access)
        val grants = if (access == null) current.folderPhotos - folder else current.folderPhotos + (folder to access)
        return write(current, current, commit = commit, grants = grants)
    }

    /** The publisher lease excludes approval changes for the duration of a send. */
    @Synchronized
    internal fun approvedPhotos(site: Site, batch: LfsTarget, actions: Set<String>?, child: ChildRepository? = null): Set<String> {
        requireCurrent(site)
        val current = load() ?: throw StaleGeneration()
        val owner = current.photoOwner(child)
        val observed = owner.observed(batch, actions)
        if (observed != owner.photoAccess && !writePhotos(current, child?.path, observed))
            throw LfsFailure(LfsProblem.Invalid)
        return observed?.allowed.orEmpty()
    }

    @Synchronized
    internal fun photoLogin(site: Site, batch: LfsTarget, child: ChildRepository? = null): Auth.Password? {
        requireCurrent(site)
        val owner = (load() ?: throw StaleGeneration()).photoOwner(child)
        val access = owner.photoAccess ?: throw LfsFailure(LfsProblem.Consent, batch)
        if (!access.matches(owner, batch) || batch.origin !in access.allowed)
            throw LfsFailure(LfsProblem.Consent, batch)
        val id = access.credentialId ?: return null
        return try {
            (credentials ?: throw CredentialsUnreadable()).photoLogin(id, access.endpointId)
        } catch (_: CredentialsUnreadable) {
            throw LfsFailure(LfsProblem.Access, batch)
        }
    }

    @Synchronized
    internal fun photoRequest(site: Site, target: LfsTarget, child: ChildRepository? = null): PhotoRequest? {
        val current = load() ?: return null
        if (site.generation != current.generation || child != null && child !in current.children) return null
        val owner = current.photoOwner(child)
        val access = owner.photoAccess ?: return null
        if (target.repository != owner.address ||
            access.endpointId != owner.endpointId(target.endpoint, access.connection)) return null
        return access.request(target.origin)
    }

    // An approval or revocation must exclude active sends but never wait for the network.
    // These edits do not replace the cache, so local readers can continue.
    private inline fun changePhotoAccess(change: () -> Boolean): Boolean {
        check(!Thread.holdsLock(this))
        if (!permit.tryAcquire()) return false
        return try {
            change()
        } finally {
            permit.release()
        }
    }

    /** The caller rechecks the stopped post under the outbox lock just before committing. */
    internal fun allowPhotos(
        request: PhotoRequest, login: Auth.Password?, schedule: () -> Boolean = { true },
        commit: ((() -> Boolean) -> Boolean),
    ): Boolean = changePhotoAccess {
        if (!schedule()) return@changePhotoAccess false
        synchronized(this) {
            val current = load() ?: return@synchronized false
            val folder = current.folderPhotos.entries.singleOrNull { it.value.revision == request.revision }
            val access = folder?.value ?: current.photoAccess ?: return@synchronized false
            if (request != access.request(request.origin)) return@synchronized false
            val next = if (login == null) {
                access.copy(allowed = access.allowed + request.origin)
            } else {
                if (request.origin != access.service || access.service !in access.allowed) return@synchronized false
                val id = try {
                    credentials?.stagePhoto(access.endpointId, login) ?: return@synchronized false
                } catch (_: CredentialsUnreadable) {
                    return@synchronized false
                }
                access.copy(credentialId = id)
            }
            val saved = writePhotos(current, folder?.key, next, commit)
            if (!saved && next.credentialId != access.credentialId) next.credentialId?.let { credentials?.retire(it) }
            saved
        }
    }

    internal fun forgetPhotos(expected: PhotoAccess, folder: String? = null): Boolean = changePhotoAccess {
        synchronized(this) {
            val current = load() ?: return@synchronized false
            val owner = if (folder == null) current.photoAccess else current.folderPhotos[folder]
            owner == expected && writePhotos(current, folder, null)
        }
    }

    fun update(change: (Site) -> Site?): Boolean {
        synchronized(this) {
            val current = load() ?: return false
            val changed = change(current) ?: return false
            if (changed.generation == current.generation) return write(changed, current)
        }
        return withPermit {
            synchronized(this) {
                // The record may have changed while this caller waited. Decide again.
                val current = load() ?: return false
                val changed = change(current) ?: return false
                write(changed, current)
            }
        }
    }

    /** The caller holds the repository permit, so the tip cannot move while it is read. */
    internal fun savedTip(site: Site): String {
        check(load() == site)
        return Publishers.localTip(repoDir(generationDir(site)), site.address, site.branch,
            checkNotNull(site.activeBranch))
    }

    /** Recheck after the last user has closed the old cache. Settings can change without the permit. */
    internal fun adoptDownload(original: Site, ready: ConnectOutcome.Ready, active: () -> Boolean): Boolean {
        val expected = ready.replacesTip ?: return false
        if (ready.address.url != original.address || ready.branch != original.activeBranch ||
            ready.credentialId != original.credentialId || ready.generation == original.generation) return false
        return withPermit {
            val same = try {
                savedTip(original) == expected
            } catch (_: Exception) {
                false
            }
            if (!same) return@withPermit false
            synchronized(this) {
                val fresh = original.copy(generation = ready.generation)
                stillStaged(generationDir(fresh), original) && active() &&
                    write(fresh, original, photos = original.photoAccess)
            }
        }
    }

    /**
     * Lock order matches the sender. Take the repository permit and lifetime lock, then the site
     * monitor, then the queue only for the atomic write. Retirement runs after the queue is released.
     */
    internal fun adoptRebuild(
        original: Site, expected: Long, tip: String, dir: File, bytes: Long,
        commit: (() -> Boolean) -> Boolean, adopted: (Site) -> Unit,
    ): Boolean = withPermit {
        if (dir.parentFile != generations || dir.name == original.generation) return@withPermit false
        if (revision != expected || savedTip(original) != tip) return@withPermit false
        val branch = checkNotNull(original.activeBranch)
        if (Publishers.localTip(repoDir(dir), original.address, original.branch, branch) != tip) return@withPermit false
        synchronized(this) {
            if (revision != expected || !stillStaged(dir, original)) return@synchronized false
            val next = original.copy(generation = dir.name, rebuiltBytes = bytes)
            write(next, original, bytes, commit, photos = original.photoAccess).also { if (it) adopted(next) }
        }
    }

    /** One adoption after all folders are ready. Neither the old downloads nor their keys
     * are retired until the new set is durable and all old readers have left. */
    internal fun adoptFolders(original: Site?, next: Site, confirm: () -> Boolean): Boolean = withPermit {
        if (!childFolders || original != null && original.generation != next.generation ||
            !next.copy(folderPhotos = next.retainedPhotoAccess(original)).validChildren())
            return@withPermit false
        val valid = try {
            if (original == null && !stillStaged(generationDir(next), null)) return@withPermit false
            if (load() != original) return@withPermit false
            val paths = next.profile.destinations()
            for (child in next.children) {
                if (paths.none(child::contains)) return@withPermit false
                val dir = File(generations, child.generation)
                if (child !in original?.children.orEmpty() && !stillStaged(dir, original)) return@withPermit false
                checkNotNull(credentials).childAuth(next, child).erase()
            }
            canChoose(next, paths)
        } catch (_: Exception) {
            false
        }
        synchronized(this) {
            valid && load() == original && (original != null || recordIsAbsent()) &&
                confirm() && write(next, original, foldersChecked = true)
        }
    }

    internal fun parentAccess(request: ChildRequest): Auth {
        check(childFolders && request.useSiteAccess)
        return checkNotNull(credentials).auth(request.parent)
    }

    internal fun stageChild(parent: Site, child: ChildRepository, auth: Auth): ChildRepository {
        check(childFolders)
        return checkNotNull(credentials).stageChild(parent, child, auth)
    }

    /** The caller holds the parent lease. Change only observed revisions, keeping concurrent settings. */
    @Synchronized
    internal fun advancePins(site: Site, verified: List<ChildRepository>): Site? {
        requireCurrent(site)
        val current = load() ?: return null
        val updated = current.children.map { child ->
            val next = verified.singleOrNull { it.path == child.path } ?: return@map child
            require(child.copy(pin = next.pin, tip = next.tip) == next)
            revalidate(current, next)
            next
        }
        val next = current.copy(children = updated)
        return next.takeIf { current == next || write(next, current, foldersChecked = true) }
    }

    internal fun childAuth(site: Site, child: ChildRepository): Auth {
        check(childFolders && child in site.children)
        return checkNotNull(credentials).childAuth(site, child)
    }

    /** Setup holds the repository permit here. An unfinished connection never changes the active slot. */
    internal fun stage(address: RemoteAddress, access: Auth): String =
        checkNotNull(credentials).stage(address, access)

    /** A cancellation can win after setup returned but before the result reached the screen. */
    @Synchronized
    internal fun discardStaged(ready: ConnectOutcome.Ready) {
        val current = load()
        if (current == null && !recordIsAbsent()) return
        if (!discardGeneration(ready.generation, current)) return
        ready.credentialId?.takeUnless { slot ->
            slot == current?.credentialId || current?.children.orEmpty().any { it.credentialId == slot }
        }?.let { credentials?.retire(it) }
    }

    @Synchronized
    internal fun discardGeneration(id: String) = discardGeneration(id, load())

    private fun discardGeneration(id: String, current: Site?): Boolean {
        if (current == null && !recordIsAbsent()) return false
        if (current?.generation == id || current?.children.orEmpty().any { it.generation == id } ||
            allocatedAt[id] != clears) return false
        plainStages.remove(id)
        if (isGenerationRootDirectory()) deleteTree(File(generations, id).toPath())
        return true
    }

    @Synchronized
    fun create(site: Site): Boolean = recordIsAbsent() && write(site, null)

    @Synchronized
    fun newGeneration(): File {
        val root = generations.toPath()
        Files.createDirectories(root)
        if (!isGenerationRootDirectory()) throw NotDirectoryException(root.toString())
        while (true) {
            val id = ByteArray(8).also(generationRandom::nextBytes).toHexString()
            try {
                return Files.createDirectory(root.resolve(id)).toFile().also { allocatedAt[id] = clears }
            } catch (_: FileAlreadyExistsException) {
                // Retry a collision without reusing the existing directory.
            }
        }
    }

    /** A setup question releases the permit. A clear or a different saved site invalidates the answer. */
    @Synchronized
    internal fun stillStaged(dir: File, original: Site?): Boolean =
        allocatedAt[dir.name] == clears && isGenerationRootDirectory() &&
            Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) && load() == original &&
            (original != null || recordIsAbsent())

    @Synchronized
    fun generationDir(site: Site): File {
        require(generationId.matches(site.generation)) { "Invalid site generation" }
        return File(generations, site.generation)
    }

    /** Only from the container's construction, before any user of the repository. */
    @Synchronized
    fun sweep() {
        val current = load()
        presence.value = current != null
        if (current == null && !recordIsAbsent()) return
        val selected = current?.children.orEmpty()
        if (current == null || RemoteAddress.parse(current.address) != null) {
            val active = selected.mapTo(hashSetOf()) { it.credentialId }
            current?.folderPhotos?.values?.mapNotNullTo(active) { it.credentialId }
            credentials?.sweepSlots(current?.credentialId, current?.photoAccess?.credentialId, active)
        }
        if (!isGenerationRootDirectory()) return
        val children = try { generations.listFiles() } catch (_: SecurityException) { null } ?: return
        for (child in children) {
            if (child.name != current?.generation && selected.none { it.generation == child.name }) deleteTree(child.toPath())
        }
    }

    fun clear(): Boolean {
        return withPermit {
            synchronized(this) {
                // Never discard a generation while the record could still name it.
                if (!deletePath(record.toPath())) return false
                presence.value = false
                plainStages.clear()
                clears++
                val stageRemoved = deletePath(File(dir, "site.json.tmp").toPath())
                val generationsRemoved = deleteTree(generations.toPath())
                val secretsRemoved = credentials?.clear() ?: true
                retired(null)
                stageRemoved && generationsRemoved && secretsRemoved
            }
        }
    }

    /** A held repository permit. Releasing it again, from any thread, does nothing. */
    internal fun interface Lease {
        fun release()
    }

    /**
     * Blocks until nobody else uses the repository, then holds the permit for a generation no record names yet: setup's own,
     * from its allocation through its publisher's close. Never call on the main thread.
     */
    internal fun lease(): Lease {
        acquirePermit()
        synchronized(this) { revision++ }
        val held = AtomicBoolean(true)
        return Lease { if (held.compareAndSet(true, false)) permit.release() }
    }

    /**
     * Blocks until nobody else uses the repository, then holds the permit for [site]'s generation. Throws [StaleGeneration],
     * holding nothing, when the record names another generation. Never call on the main thread.
     */
    internal fun lease(site: Site): Lease {
        val lease = lease()
        try {
            requireCurrent(site)
        } catch (error: Throwable) {
            lease.release()
            throw error
        }
        return lease
    }

    // A write is not done when the waiting thread is interrupted.
    private inline fun withPermit(block: () -> Boolean): Boolean {
        try {
            acquirePermit()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        try {
            val write = lifetime.writeLock()
            try {
                write.lockInterruptibly()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            try {
                return block()
            } finally {
                write.unlock()
            }
        } finally {
            permit.release()
        }
    }

    /** Pin a generation for a short local object read. Publishers may move refs but never modify a blob. */
    internal fun <T> readGeneration(site: Site, block: (File) -> T): T {
        check(!Thread.holdsLock(this))
        val read = lifetime.readLock()
        read.lockInterruptibly()
        try {
            requireCurrent(site)
            return block(generationDir(site))
        } finally {
            read.unlock()
        }
    }

    private fun requireCurrent(site: Site) {
        val current = load()
        if (current == null || current.generation != site.generation || current.address != site.address ||
            current.branch != site.branch || current.resolvedBranch != site.resolvedBranch ||
            current.credentialId != site.credentialId || current.children != site.children) throw StaleGeneration()
    }

    private fun acquirePermit() {
        check(!Thread.holdsLock(this)) { "the repository permit is taken before the store's lock" }
        permit.acquire()
    }

    // A clear after the allocation deleted the generation, so the setup outcome that names it is never adopted.
    private fun clearedSinceAllocation(generation: String): Boolean = allocatedAt[generation]?.let { it != clears } == true

    // Unlike !exists, notExists is false when existence cannot be determined.
    internal fun recordIsAbsent(): Boolean = try {
        Files.notExists(record.toPath(), NOFOLLOW_LINKS)
    } catch (_: SecurityException) {
        false
    }

    private fun isGenerationRootDirectory(): Boolean = try {
        Files.isDirectory(generations.toPath(), NOFOLLOW_LINKS)
    } catch (_: SecurityException) {
        false
    }
}

private val siteJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
private val generationId = Regex("0|[0-9a-f]{16}")
private val generationRandom = SecureRandom()

private fun deletePath(path: Path): Boolean = try {
    Files.deleteIfExists(path)
    true
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}

private fun deleteTree(path: Path): Boolean = try {
    if (!Files.notExists(path, NOFOLLOW_LINKS)) {
        // walkFileTree does not follow links by default, including at the tree root.
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return CONTINUE
            }
        })
    }
    true
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}
