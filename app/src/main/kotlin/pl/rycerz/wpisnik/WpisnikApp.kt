package pl.rycerz.wpisnik

import android.app.Application
import pl.rycerz.wpisnik.data.SettingsStore
import java.io.File

open class WpisnikApp : Application() {
    internal val settings by lazy { SettingsStore(getSharedPreferences("settings", MODE_PRIVATE)) }
    val container: AppContainer by lazy { createContainer() }

    protected open fun createContainer(): AppContainer = AppContainer(this)

    override fun onCreate() {
        // First: JGit and anything else resolving the home directory must see the app's own.
        System.setProperty("user.home", File(filesDir, "home").apply { mkdirs() }.path)
        super.onCreate()
    }
}
