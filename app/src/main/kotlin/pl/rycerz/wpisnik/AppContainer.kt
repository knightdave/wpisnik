package pl.rycerz.wpisnik

import android.content.Context
import android.os.SystemClock
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.data.AppPrefs
import pl.rycerz.wpisnik.data.CredentialStore
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.SITE_DIR
import pl.rycerz.wpisnik.data.SettingsStorageQueue
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteSetup
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.keystoreKey as androidKeystoreKey
import pl.rycerz.wpisnik.data.open
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.outbox.OutboxActions
import pl.rycerz.wpisnik.outbox.OutboxScheduler
import pl.rycerz.wpisnik.outbox.OutboxSender
import pl.rycerz.wpisnik.outbox.SendRun
import pl.rycerz.wpisnik.outbox.WorkOutboxScheduler
import java.io.File
import java.net.URI
import java.net.URISyntaxException
import java.time.OffsetDateTime
import javax.crypto.SecretKey

/** The process shares the stores and their locks through the application's container. */
open class AppContainer(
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
    val siteStore = SiteStore(siteDir, retired = ::forgetPostCaches)
    val hostKeys = HostKeyStore(File(siteDir, "host-keys.json"))
    val outbox = Outbox(File(siteDir, "outbox"), SystemClock::elapsedRealtimeNanos)

    // Both made on first use, so creating the container never touches WorkManager.
    val outboxScheduler: OutboxScheduler by lazy { createOutboxScheduler() }
    val outboxActions: OutboxActions by lazy { OutboxActions(outbox, siteStore, ::postCache, outboxScheduler, clock) }

    init {
        siteStore.sweep()
    }

    /** One shared instance per generation, kept until adoption or clear retires that generation. */
    fun postCache(site: Site): PostCache {
        val file = File(siteStore.generationDir(site), "post-cache.json")
        return synchronized(postCaches) { postCaches.getOrPut(site.generation) { PostCache(file) } }
    }

    // A null generation: clear retired every generation.
    private fun forgetPostCaches(generation: String?) {
        synchronized(postCaches) {
            if (generation == null) postCaches.clear() else postCaches.remove(generation)
        }
    }

    protected open fun createOutboxScheduler(): OutboxScheduler = WorkOutboxScheduler(context)

    /** One blocking run of the sender, for the worker; call off the main thread. */
    open fun runOutbox(): SendRun = OutboxSender(outbox, siteStore, hostKeys, ::storedKeyAuth, ::postCache).run()

    // Never generates a key (Decision 24): a missing or unreadable one gives the items attention KeyUnreadable.
    private fun storedKeyAuth(): Auth = when (val read = credentials.sshKey()) {
        CredentialStore.KeyRead.Missing, CredentialStore.KeyRead.Unreadable -> throw CredentialsUnreadable()
        is CredentialStore.KeyRead.Present -> Auth.SshKey(read.key.privateKey)
    }

    /** Lets WorkManager send what waits, keeping a run that is already enqueued; call off the main thread. */
    fun onAppOpened() {
        if (outbox.hasWaiting()) outboxScheduler.onAppOpened()
    }

    open fun siteSetup(): SiteSetup = SiteSetup(siteStore, hostKeys)

    open fun openPublisher(): Publisher? {
        val site = siteStore.load() ?: return null
        val key = when (val read = credentials.sshKey()) {
            CredentialStore.KeyRead.Missing, CredentialStore.KeyRead.Unreadable -> throw CredentialsUnreadable()
            is CredentialStore.KeyRead.Present -> read.key
        }
        val auth = Auth.SshKey(key.privateKey)
        return try {
            siteStore.open(site, auth, hostKeys)
        } catch (_: SiteStore.StaleGeneration) {
            // Repair adopted another generation while this caller waited. A second change propagates.
            siteStore.open(siteStore.load() ?: return null, auth, hostKeys)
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
