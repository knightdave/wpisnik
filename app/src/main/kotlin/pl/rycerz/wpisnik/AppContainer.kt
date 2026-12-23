package pl.rycerz.wpisnik

import android.content.Context
import pl.rycerz.wpisnik.ui.needsLocalAccess
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.core.site.SiteLearn
import pl.rycerz.wpisnik.data.AppPrefs
import pl.rycerz.wpisnik.data.CacheRebuild
import pl.rycerz.wpisnik.data.CredentialStore
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.RebuildWork
import pl.rycerz.wpisnik.data.SITE_DIR
import pl.rycerz.wpisnik.data.SettingsStorageQueue
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteSetup
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.keystoreKey as androidKeystoreKey
import pl.rycerz.wpisnik.data.localHost
import pl.rycerz.wpisnik.data.open
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.outbox.OutboxActions
import pl.rycerz.wpisnik.outbox.OutboxScheduler
import pl.rycerz.wpisnik.outbox.OutboxSender
import pl.rycerz.wpisnik.outbox.SendRun
import pl.rycerz.wpisnik.outbox.WorkOutboxScheduler
import pl.rycerz.wpisnik.photos.PhotoInputs
import java.io.File
import java.net.URI
import java.net.URISyntaxException
import java.time.OffsetDateTime
import javax.crypto.SecretKey

/** The process shares the stores and their locks through the application's container. */
open class AppContainer internal constructor(
    private val context: Context,
    keystoreKey: () -> SecretKey = ::androidKeystoreKey,
    val clock: () -> OffsetDateTime = { OffsetDateTime.now() },
) {
    val prefs = AppPrefs(context)
    internal val settingsStorage = SettingsStorageQueue()
    val siteDir = File(context.filesDir, SITE_DIR)
    val credentials = CredentialStore(File(siteDir, "credentials"), keystoreKey)

    // One shared cache per generation, so that every writer's update reaches Home. Dropped only when the generation retires.
    private val postCaches = HashMap<String, PostCache>()
    val siteStore = SiteStore(siteDir, retired = ::forgetPostCaches, credentials = credentials, childFolders = true)
    val hostKeys = HostKeyStore(File(siteDir, "host-keys.json"))
    val outbox = Outbox(File(siteDir, "outbox"), SystemClock::elapsedRealtimeNanos)
    internal val photoInputs = PhotoInputs(context, outbox.photos) { prefs.photoSize.value }

    internal val postReader = pl.rycerz.wpisnik.data.PostReader(siteStore, outbox, hostKeys, context.cacheDir, ::access)

    // Resolve these lazily so creating the container never touches WorkManager.
    val outboxScheduler: OutboxScheduler by lazy { createOutboxScheduler() }
    internal val savedCopies by lazy {
        pl.rycerz.wpisnik.outbox.SavedCopies(outbox, siteStore, outboxActions, postReader::cachedImage)
    }

    val outboxActions: OutboxActions by lazy {
        OutboxActions(outbox, siteStore, ::postCache, outboxScheduler, clock)
    }

    /** Whether the phone has a default network. Made on first use, which registers a callback: read it first off the main thread. */
    val online: StateFlow<Boolean> by lazy { createOnline() }
    private val unmetered = MutableStateFlow(false)
    internal val previewNetwork = unmetered.asStateFlow()

    internal fun canLoadPreview(address: String): Boolean {
        val host = RemoteAddress.parse(address)?.host ?: return false
        return previewNetwork.value && (!context.needsLocalAccess() || !localHost(host))
    }

    init {
        siteStore.sweep()
        photoInputs.sweep()
        photoInputs.prunePreviews {
            siteStore.load()?.let { site ->
                buildSet {
                    for (post in postCache(site).posts()) {
                        post.thumbnail?.let { add(it.sha256) }
                        post.cover?.let { add(it.blobId) }
                        post.images.forEach { add(it.blobId) }
                    }
                }
            }.orEmpty()
        }
    }

    /** One shared instance per generation, kept until adoption or clear retires that generation. */
    fun postCache(site: Site): PostCache {
        val file = File(siteStore.generationDir(site), "post-cache.json")
        return synchronized(postCaches) { postCaches.getOrPut(site.generation) { PostCache(file, photoInputs::keepPreview) } }
    }

    /** Home calls this before closing its sync lease. The returned transfer runs after close. */
    internal fun prepareRebuild(cache: PostCache, result: SyncResult): RebuildWork? {
        val site = siteStore.load() ?: return null
        if (postCache(site) !== cache) return null
        return CacheRebuild(siteStore, outbox, hostKeys, ::access).prepare(site, result, cache) { next ->
            // The site monitor still excludes new readers. Home keeps its existing subscription.
            synchronized(postCaches) { postCaches[next.generation] = cache }
        }
    }

    // A null generation: clear retired every generation.
    private fun forgetPostCaches(generation: String?) {
        synchronized(postCaches) {
            if (generation == null) postCaches.clear() else postCaches.remove(generation)
        }
        if (generation == null) photoInputs.prunePreviews { emptySet() }
    }

    // Registered first: from then on the callback reports every change of the default network. The read that follows
    // gives the first value only while no callback has arrived, so a network lost in between cannot leave it true. Never
    // unregistered: the flow lives as long as the process. A captive network counts as online.
    protected open fun createOnline(): StateFlow<Boolean> {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val online = MutableStateFlow(false)
        val lock = Any()
        var heard = false
        var current: Network? = null
        var validated: Boolean? = null
        fun checkQueue() {
            // Never wait for disk or WorkManager on the connectivity callback.
            (context.applicationContext as WpisnikApp).processScope.launch { onAppOpened() }
        }
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(lock) {
                    heard = true
                    if (current == network) return
                    unmetered.value = false
                    current = network
                    validated = null
                    online.value = true
                }
                // A direct handover can keep online true.
                checkQueue()
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                // A captive portal can clear without a new default network. Do not require validation to use a
                // private server, or count the first capabilities event as a second connection.
                val usable = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val recovered = synchronized(lock) {
                    if (network != current) return
                    unmetered.value = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    val restored = validated == false && usable
                    validated = usable
                    restored
                }
                if (recovered) checkQueue()
            }

            override fun onLost(network: Network) = synchronized(lock) {
                heard = true
                if (current == network) {
                    current = null
                    online.value = false
                    unmetered.value = false
                }
            }
        })
        val active = connectivity.activeNetwork
        synchronized(lock) {
            if (!heard) {
                current = active
                online.value = active != null
            }
        }
        return online.asStateFlow()
    }

    protected open fun createOutboxScheduler(): OutboxScheduler = WorkOutboxScheduler(context)

    /** One blocking run of the sender, for the worker; call off the main thread. */
    open fun runOutbox(): SendRun = OutboxSender(outbox, siteStore, hostKeys, ::access, ::postCache,
        needsLocalAccess = context::needsLocalAccess).run()

    // Read a private copy while the slot is still current. Never generate a key for background work.
    private fun access(site: Site): Auth = siteStore.readGeneration(site) { credentials.auth(site) }

    /** Recheck a waiting queue on foreground return or a new network. Call off the main thread. */
    fun onAppOpened() {
        outbox.recoverDelivery { outboxScheduler }
        addPostTimes()
    }

    /** Earlier versions could save a date format without the time, although some of the site's posts have one. */
    private fun addPostTimes() {
        val site = siteStore.load() ?: return
        // Read outside the site lock: a cold cache waits for a running refresh.
        val dates = postCache(site).posts().mapNotNull { post -> post.link?.date?.let { post.path to it } }
        val profile = SiteLearn.withPostTimes(site.profile, dates)
        if (profile != site.profile) siteStore.update { if (it == site) it.copy(profile = profile) else null }
    }

    open fun siteSetup(): SiteSetup = SiteSetup(siteStore, hostKeys)

    open fun openPublisher(): Publisher? {
        val site = siteStore.load() ?: return null
        return try {
            siteStore.open(site, access(site), hostKeys)
        } catch (_: SiteStore.StaleGeneration) {
            // Repair adopted another generation while this caller waited. A second change propagates.
            val repaired = siteStore.load() ?: return null
            siteStore.open(repaired, access(repaired), hostKeys)
        }
    }

    fun siteName(site: Site): String {
        val host = try {
            site.profile.siteUrl?.let { URI(it).host }
        } catch (_: URISyntaxException) {
            null
        }
        return host ?: RemoteAddress.parse(site.address)?.name ?: site.address
    }
}
