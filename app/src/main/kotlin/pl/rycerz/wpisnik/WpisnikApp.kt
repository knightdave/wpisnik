package pl.rycerz.wpisnik

import android.app.Application
import androidx.work.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import pl.rycerz.wpisnik.data.SettingsStore
import pl.rycerz.wpisnik.photos.ShareInbox
import java.io.File

open class WpisnikApp : Application(), Configuration.Provider {
    internal val settings by lazy { SettingsStore(getSharedPreferences("settings", MODE_PRIVATE)) }
    val container: AppContainer by lazy { createContainer() }

    protected open fun createContainer(): AppContainer = AppContainer(this)

    // Work of the process, not of a screen: it runs on IO and outlives any composition. Tests await its jobs.
    internal val processScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val shares = ShareInbox(this)

    /**
     * On every start of the screen: on the process scope, obtains the container and lets WorkManager send what waits
     * ([AppContainer.onAppOpened]), so neither the caller nor the first frame waits for it.
     */
    fun checkOutbox() {
        processScope.launch { container.onAppOpened() }
    }

    // WorkManager starts on its first use with the default configuration; the manifest removes its startup initializer.
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        // First: JGit and anything else resolving the home directory must see the app's own.
        System.setProperty("user.home", File(filesDir, "home").apply { mkdirs() }.path)
        super.onCreate()
    }
}
