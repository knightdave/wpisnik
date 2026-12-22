package pl.rycerz.wpisnik.data

import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.RemoteAddress
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** No name resolution here. Only a parsed server address can reach the permission question. */
internal fun localHost(host: String): Boolean {
    val name = host.removeSuffix(".")
    if (name.endsWith(".local", ignoreCase = true)) return name.split('.').all { it.isNotEmpty() }
    val parts = host.split('.')
    if (parts.size != 4) return false
    val bytes = ByteArray(4)
    for ((index, part) in parts.withIndex()) {
        if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return false
        bytes[index] = (part.toIntOrNull()?.takeIf { it <= 255 } ?: return false).toByte()
    }
    return InetAddress.getByAddress(bytes).isLocalEndpoint()
}

private fun InetAddress.isLocalEndpoint(): Boolean = isLinkLocalAddress ||
    if (this is Inet4Address) isSiteLocalAddress else (address[0].toInt() and 0xfe) == 0xfc

// Android's connect failure can name the actual peer. Never display or save the exception text.
private val attemptedPeer = Regex("""^failed to connect to [^/\s]*/([0-9a-fA-F.:]+) \(port ([0-9]+)\)""")

/** Called on IO only after an explicit attempt failed. A mixed DNS answer alone proves nothing. */
internal fun RemoteAddress.failedLocally(
    error: GitError, resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName,
): Boolean {
    if (error !is GitError.NoConnection) return false
    return failedLocally(host, port, error, resolve)
}

internal fun failedLocally(
    host: String, port: Int, error: Exception, resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName,
): Boolean {
    val cause = generateSequence<Throwable>(error) { it.cause }.take(16).firstOrNull {
        it is ConnectException || it is SocketTimeoutException || it is NoRouteToHostException || it is UnknownHostException
    } ?: return false
    if (cause is UnknownHostException) return false
    val peer = attemptedPeer.find(cause.message.orEmpty())?.groupValues
    if (peer != null) {
        if (peer[2].toIntOrNull() != port) return false
        // A colon makes this a numeric IPv6 parse. Never resolve a name from a diagnostic.
        if (':' !in peer[1]) return localHost(peer[1])
        return try {
            InetAddress.getByName(peer[1]).isLocalEndpoint()
        } catch (_: UnknownHostException) {
            false
        }
    }
    val endpoints = try {
        resolve(host)
    } catch (_: UnknownHostException) {
        return false
    } catch (_: SecurityException) {
        return false
    }
    return endpoints.isNotEmpty() && endpoints.all { it.isLocalEndpoint() }
}
