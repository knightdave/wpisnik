package pl.rycerz.wpisnik

import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.QueueResult
import java.time.OffsetDateTime
import javax.crypto.KeyGenerator

/** The real [AppContainer.createOnline]: TestWpisnikApp replaces it everywhere else. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestWpisnikApp::class)
class AppContainerOnlineTest {
    private val app = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun container() = object : AppContainer(app, { key }) {
        override fun createOutboxScheduler() = app.scheduler
    }

    private fun queuePost(container: AppContainer) {
        val draft = PostDraft("Waiting for a connection.", "src/content/post", language = "en")
        val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
        val id = container.outbox.saveDraft(null, draft)!!
        assertTrue(container.outbox.queue(id, draft, PostFile.prepare(workedExample, draft, time), time,
            Destination("git@git.example.org:ola/blog.git", "main"), emptyList()) is QueueResult.Queued)
    }

    @Test fun reconnectChecksTheQueueWithoutReopeningTheActivity() {
        val container = container()
        val network = connectivity.activeNetwork!!
        assertTrue(container.online.value)
        val callback = shadowOf(connectivity).networkCallbacks.single()
        callback.onLost(network)
        callback.onAvailable(network)
        app.awaitProcessWork()
        assertTrue(app.scheduler.calls.isEmpty())

        queuePost(container)
        callback.onLost(network)
        app.awaitProcessWork()
        assertTrue(app.scheduler.calls.isEmpty())
        val replacement = ShadowNetwork.newInstance(8)
        callback.onAvailable(replacement)
        callback.onAvailable(replacement)
        app.awaitProcessWork()
        assertEquals(listOf("onAppOpened"), app.scheduler.calls)
        // A direct handover between two default networks need not have an intervening offline state.
        callback.onAvailable(ShadowNetwork.newInstance(9))
        app.awaitProcessWork()
        assertEquals(List(2) { "onAppOpened" }, app.scheduler.calls)
    }

    @Test fun theSameNetworkCanRegainInternetAccessWithoutAHandover() {
        val container = container()
        val network = connectivity.activeNetwork!!
        assertTrue(container.online.value)
        val callback = shadowOf(connectivity).networkCallbacks.single()
        queuePost(container)
        val connected = ShadowNetworkCapabilities.newInstance()
        shadowOf(connected).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val captive = ShadowNetworkCapabilities.newInstance()
        callback.onCapabilitiesChanged(network, connected)
        callback.onCapabilitiesChanged(network, captive)
        callback.onCapabilitiesChanged(ShadowNetwork.newInstance(8), connected)
        app.awaitProcessWork()
        assertTrue(app.scheduler.calls.isEmpty())
        callback.onCapabilitiesChanged(network, connected)
        callback.onCapabilitiesChanged(network, connected)
        app.awaitProcessWork()
        assertEquals(listOf("onAppOpened"), app.scheduler.calls)
    }

    @Test fun anActiveNetworkStartsOnlineAndTheDefaultNetworkCallbackFlipsIt() {
        val network = connectivity.activeNetwork
        assertNotNull(network)
        val container = container()
        val online = container.online
        assertTrue(online.value)
        assertSame(online, container.online)
        val callback = shadowOf(connectivity).networkCallbacks.single()
        callback.onLost(network!!)
        assertFalse(online.value)
        callback.onAvailable(ShadowNetwork.newInstance(7))
        assertTrue(online.value)
        // Created once: a second read registers nothing more.
        container.online
        assertEquals(1, shadowOf(connectivity).networkCallbacks.size)
    }

    @Test fun noActiveNetworkStartsOfflineUntilADefaultNetworkIsAvailable() {
        shadowOf(connectivity).setActiveNetworkInfo(null)
        assertNull(connectivity.activeNetwork)
        val online = container().online
        assertFalse(online.value)
        val callback = shadowOf(connectivity).networkCallbacks.single()
        val network = ShadowNetwork.newInstance(7)
        callback.onAvailable(network)
        assertTrue(online.value)
        callback.onLost(network)
        assertFalse(online.value)
    }

    // The default network goes away while the callback is being registered: no callback ever reports it, so only a
    // read made after the registration can tell.
    @Config(shadows = [LosingOnRegistration::class])
    @Test fun lossDuringRegistrationStartsOffline() {
        assertNotNull(connectivity.activeNetwork)
        val online = container().online
        assertNull(connectivity.activeNetwork)
        assertEquals(1, shadowOf(connectivity).networkCallbacks.size)
        assertFalse(online.value)
    }

    // A default network arrives while the first value is read, and the read still says there is none: the callback,
    // which is newer, wins over the read.
    @Config(shadows = [AvailableDuringRead::class])
    @Test fun aCallbackDuringTheInitialReadWinsOverIt() {
        shadowOf(connectivity).setActiveNetworkInfo(null)
        val online = container().online
        assertTrue(online.value)
        assertEquals(1, shadowOf(connectivity).networkCallbacks.size)
    }
}

/** The connectivity shadow, except that the first read of the active network reports a new default network to every
 * registered callback before it answers as before (none). */
@Implements(ConnectivityManager::class)
class AvailableDuringRead : ShadowConnectivityManager() {
    private var delivered = false

    @Implementation
    override fun getActiveNetwork(): Network? {
        if (!delivered && networkCallbacks.isNotEmpty()) {
            delivered = true
            networkCallbacks.forEach { it.onAvailable(ShadowNetwork.newInstance(7)) }
        }
        return super.getActiveNetwork()
    }
}

/** The connectivity shadow, except that the active network is lost while a default network callback is registered. */
@Implements(ConnectivityManager::class)
class LosingOnRegistration : ShadowConnectivityManager() {
    @Implementation
    override fun registerDefaultNetworkCallback(networkCallback: NetworkCallback) {
        setActiveNetworkInfo(null)
        super.registerDefaultNetworkCallback(networkCallback)
    }

    @Implementation
    override fun registerDefaultNetworkCallback(networkCallback: NetworkCallback, handler: Handler?) {
        setActiveNetworkInfo(null)
        super.registerDefaultNetworkCallback(networkCallback, handler)
    }
}
