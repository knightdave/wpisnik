package pl.rycerz.wpisnik

import android.content.SharedPreferences
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.SyncProgress
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.data.SiteSetup
import java.time.OffsetDateTime
import javax.crypto.KeyGenerator

class TestWpisnikApp : WpisnikApp() {
    var beforeSettingsCommit: (() -> Boolean)? = null
    var beforeSettingsRead: (() -> Unit)? = null

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val prefs = super.getSharedPreferences(name, mode)
        if (name != "settings") return prefs
        return object : SharedPreferences by prefs {
            override fun getBoolean(key: String, defValue: Boolean): Boolean {
                beforeSettingsRead?.invoke()
                return prefs.getBoolean(key, defValue)
            }

            override fun edit(): SharedPreferences.Editor {
                val editor = prefs.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putBoolean(key: String, value: Boolean) = apply { editor.putBoolean(key, value) }
                    override fun putString(key: String, value: String?) = apply { editor.putString(key, value) }
                    override fun putInt(key: String, value: Int) = apply { editor.putInt(key, value) }
                    override fun commit() = beforeSettingsCommit?.invoke() != false && editor.commit()
                }
            }
        }
    }

    var beforeContainerCreation: (() -> Unit)? = null
    var setupFactory: ((AppContainer) -> SiteSetup)? = null
    var publisherFactory: ((AppContainer) -> Publisher?) = { OfflinePublisher }

    override fun createContainer(): AppContainer {
        beforeContainerCreation?.invoke()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val now = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
        return object : AppContainer(this, { key }, { now }) {
            override fun siteSetup(): SiteSetup = setupFactory?.invoke(this)
                ?: SiteSetup(siteStore, hostKeys) { _, _, _ -> OfflinePublisher }

            override fun openPublisher(): Publisher? = publisherFactory(this)
        }
    }
}

object OfflinePublisher : Publisher {
    override fun list(prefix: String) = emptyList<TreeEntry>()
    override fun read(path: String): ByteArray? = null
    override fun check(): Nothing = throw GitError.NoConnection(null)
    override fun sync(allowFullTip: Boolean, progress: (SyncProgress) -> Unit): Nothing = throw GitError.NoConnection(null)
    override fun fetch(paths: List<String>): Nothing = throw GitError.NoConnection(null)
    override fun publish(changes: List<Change>, author: Identity): Nothing = throw GitError.NoConnection(null)
    override fun close() = Unit
}
