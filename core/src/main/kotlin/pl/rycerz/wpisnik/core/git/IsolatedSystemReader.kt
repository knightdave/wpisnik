package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.storage.file.FileBasedConfig
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.SystemReader

internal object IsolatedSystemReader {
    @Synchronized
    fun install() {
        val current = SystemReader.getInstance()
        if (current !is IsolatedReader) SystemReader.setInstance(IsolatedReader(current))
    }

    private class IsolatedReader(delegate: SystemReader) : SystemReader.Delegate(delegate) {
        override fun openUserConfig(parent: Config?, fs: FS) = emptyConfig(parent, fs)
        override fun openSystemConfig(parent: Config?, fs: FS) = emptyConfig(parent, fs)
        override fun openJGitConfig(parent: Config?, fs: FS) = emptyConfig(parent, fs)
    }

    private fun emptyConfig(parent: Config?, fs: FS): FileBasedConfig = object : FileBasedConfig(parent, null, fs) {
        override fun isOutdated() = false   // No file to stat, even when JGit refreshes the config.
        override fun load() = clear()
        override fun save() = Unit
    }
}
