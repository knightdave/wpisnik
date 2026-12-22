package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.transport.URIish
import java.net.URI
import java.net.URISyntaxException

/** A repository address without embedded authentication data. */
data class RemoteAddress(val url: String, val kind: Kind, val host: String, val port: Int, val name: String) {
    enum class Kind { SSH, HTTPS }

    /** Only offer the same sign-in when both transports use exactly the same identity. */
    fun canShareAccessWith(other: RemoteAddress): Boolean =
        parse(url) == this && parse(other.url) == other &&
            kind == other.kind && host.equals(other.host, ignoreCase = true) && port == other.port &&
            parseTransportAddress(url, false)?.user == parseTransportAddress(other.url, false)?.user

    companion object {
        fun parse(text: String): RemoteAddress? {
            val url = text.trim()
            val uri = parseTransportAddress(url, allowHttp = false) ?: return null
            val kind = if (uri.scheme == "https") Kind.HTTPS else Kind.SSH
            val port = if (uri.port > 0) uri.port else if (kind == Kind.SSH) 22 else 443
            val name = lastPathSegment(uri.path).removeSuffix(".git")
            return RemoteAddress(url, kind, uri.host, port, name)
        }
    }
}

private val AUTHORITY = Regex("(?:([A-Za-z0-9._-]+)@)?([A-Za-z0-9][A-Za-z0-9.-]*)(?::([0-9]+))?")

// The publisher also admits HTTP for the existing Git fixtures.
internal fun parseTransportAddress(url: String, allowHttp: Boolean): URIish? {
    // The Git config storing this address is UTF-8.
    if (!Charsets.UTF_8.newEncoder().canEncode(url)) return null
    // URIish decodes percent escapes in full URIs; the checked text must be the transport text.
    if (url.any { it == '%' || it == '?' || it == '#' || it.isWhitespace() || it.isISOControl() }) return null
    val colon = url.indexOf(':')
    if (colon < 1) return null
    val at = url.indexOf('@')
    if (at != url.lastIndexOf('@')) return null

    val scheme = if (url.startsWith("://", colon) && at !in 0 until colon) url.substring(0, colon) else null
    if (scheme != null && scheme != "ssh" && scheme != "https" && !(allowHttp && scheme == "http")) return null
    val authorityStart = if (scheme == null) 0 else colon + 3
    val pathStart = if (scheme == null) colon + 1 else url.indexOf('/', authorityStart)
    if (pathStart < 0 || (scheme == null && at > colon)) return null // Do not mistake scp user:password@host for a path.
    val path = url.substring(pathStart)
    if (lastPathSegment(path).isEmpty()) return null

    val authorityEnd = if (scheme == null) colon else pathStart
    val authority = AUTHORITY.matchEntire(url.substring(authorityStart, authorityEnd)) ?: return null
    val user = authority.groups[1]?.value
    // Git reads transport::address as a remote helper, even when URIish sees an scp path.
    if (scheme == null && user == null && path.startsWith(':')) return null
    if (user != null && scheme != null && scheme != "ssh") return null
    val host = authority.groupValues[2]
    val port = authority.groups[3]?.value?.let { it.toIntOrNull()?.takeIf { n -> n in 1..65535 } ?: return null } ?: -1

    // RemoteOnlyHttp constructs its origin with java.net.URI, which is stricter than URIish.
    if (scheme == "https" || scheme == "http") {
        val origin = try { URI(url) } catch (_: URISyntaxException) { return null }
        if (origin.host != host || origin.port != port || origin.rawPath != path) return null
    }
    val uri = try { URIish(url) } catch (_: URISyntaxException) { return null }
    // Refuse ambiguous forms, including the leading slash URIish drops before ~ or a drive letter.
    return uri.takeIf {
        it.scheme == scheme && it.host == host && it.port == port && it.user == user && it.pass == null && it.path == path
    }
}

private fun lastPathSegment(path: String): String = path.trimEnd('/').substringAfterLast('/')
