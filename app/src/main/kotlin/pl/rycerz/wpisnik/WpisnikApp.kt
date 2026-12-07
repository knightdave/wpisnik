package pl.rycerz.wpisnik

import android.app.Application
import androidx.work.Configuration
import pl.rycerz.wpisnik.data.SettingsStore
import java.io.File

open class WpisnikApp : Application(), Configuration.Provider {
    internal val settings by lazy { SettingsStore(getSharedPreferences("settings", MODE_PRIVATE)) }
    val container: AppContainer by lazy { createContainer() }

    protected open fun createContainer(): AppContainer = AppContainer(this)

    // WorkManager starts on its first use with the default configuration; the manifest removes its startup initializer.
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        // First: JGit and anything else resolving the home directory must see the app's own.
        System.setProperty("user.home", File(filesDir, "home").apply { mkdirs() }.path)
        super.onCreate()
    }
}
