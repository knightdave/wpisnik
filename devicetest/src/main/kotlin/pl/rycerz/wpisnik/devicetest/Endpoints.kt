package pl.rycerz.wpisnik.devicetest

import org.eclipse.jgit.transport.URIish
import java.net.URI
import java.net.URISyntaxException

/** Allows gate listeners on loopback or, on an emulator only, its host alias. Never resolves DNS. */
object Endpoints {
    fun refused(urls: List<String>, onEmulator: Boolean): String? =
        urls.firstOrNull { !allowed(it, onEmulator) }

    private fun allowed(url: String, onEmulator: Boolean): Boolean {
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return false
        }
        if (uri.host != "127.0.0.1" && !(onEmulator && uri.host == "10.0.2.2")) return false
        if (uri.port !in 18700..18739 || uri.rawQuery != null || uri.rawFragment != null) return false
        if (uri.scheme == "https") return uri.rawUserInfo == null
        if (uri.scheme != "ssh") return false
        val user = uri.rawUserInfo
        if (user != null && !gateUser.matches(user)) return false
        val transport = try {
            URIish(url)
        } catch (_: URISyntaxException) {
            return false
        }
        return transport.host == uri.host && transport.port == uri.port && transport.user == user && transport.pass == null
    }

    private val gateUser = Regex("[A-Za-z0-9._-]+")
}
