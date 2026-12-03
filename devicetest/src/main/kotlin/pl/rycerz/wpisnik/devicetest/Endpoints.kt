package pl.rycerz.wpisnik.devicetest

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
        return (uri.scheme == "ssh" || (uri.scheme == "https" && uri.rawUserInfo == null)) &&
            (uri.host == "127.0.0.1" || (onEmulator && uri.host == "10.0.2.2")) &&
            uri.port in 18700..18739
    }
}
