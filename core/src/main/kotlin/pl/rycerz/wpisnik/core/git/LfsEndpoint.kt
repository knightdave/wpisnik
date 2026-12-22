package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.lib.Config
import java.net.URI
import java.util.Base64

enum class LfsProblem { Missing, Access, Trust, Invalid, Retry, Consent, LocalNetwork }

/** A storage approval belongs to one endpoint of one configured repository. Never retain signed URLs. */
data class LfsTarget(val repository: String, val endpoint: String, val origin: String)

class LfsAccess(
    val approvals: Set<LfsTarget>,
    val credentials: (LfsTarget) -> Auth.Password? = { null },
    val deniedLocally: (host: String, port: Int, failure: Exception) -> Boolean = { _, _, _ -> false },
    val network: (host: String) -> Boolean,
)

class LfsFailure(
    val problem: LfsProblem,
    val target: LfsTarget? = null,
    val rejected: HostKeyOffer? = null,
) : Exception(problem.name)

internal fun validLfs(condition: Boolean) {
    if (!condition) throw LfsFailure(LfsProblem.Invalid)
}

internal fun lfsEndpoint(local: Config, tip: ByteArray?, remote: RemoteAddress): URI? {
    fun Config.setting(trusted: Boolean) = getString("lfs", null, "pushurl")
        ?: (if (trusted) getString("remote", "origin", "lfspushurl") else null)
        ?: getString("lfs", null, "url")
        ?: getString("remote", "origin", "lfsurl")

    fun fromTip(): String? {
        if (tip == null) return null
        validLfs(tip.size <= 64 * 1024)
        // No filesystem, includes, inherited config, custom transfers or credential helpers.
        return Config().apply { fromText(tip.decodeToString(throwOnInvalidSequence = true)) }.setting(false)
    }

    val configured = local.setting(true) ?: fromTip()
    if (configured != null) return lfsAddress(configured, endpoint = true)
    if (remote.kind == RemoteAddress.Kind.SSH) return null
    val repo = remote.url.trimEnd('/')
    val base = if (repo.endsWith(".git")) repo else "$repo.git"
    return lfsAddress("$base/info/lfs", endpoint = true)
}

internal fun lfsAddress(value: String, endpoint: Boolean): URI {
    validLfs(value.length in 1..8192 && value.none { it.isISOControl() || it.isWhitespace() })
    val uri = URI(value)
    validLfs(uri.scheme == "https" && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null &&
        uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535) &&
        !uri.rawAuthority.endsWith(':') && (!endpoint || uri.rawQuery == null))
    val path = uri.path
    validLfs("//" !in path && path.none { it == '\\' || it == '%' || it.isISOControl() } &&
        path.count { it == '/' } == uri.rawPath.count { it == '/' } &&
        path.split('/').none { it == "." || it == ".." })
    return if (endpoint) URI(value.trimEnd('/')) else uri
}

internal fun URI.lfsOrigin(): String =
    "https://" + host.lowercase() + if (port == -1 || port == 443) "" else ":$port"

internal class LfsSite(private val remote: RemoteSpec, private val access: LfsAccess, val endpoint: URI) {
    private val gitOrigin = if (remote.auth is Auth.Password) URI(remote.url).lfsOrigin() else null
    private val batch = target(endpoint)

    private fun target(uri: URI) = LfsTarget(remote.url, endpoint.toASCIIString(), uri.lfsOrigin())

    fun approve(uri: URI) {
        val requested = target(uri)
        if ((requested.origin != gitOrigin || batch.origin != gitOrigin) && requested !in access.approvals)
            throw LfsFailure(LfsProblem.Consent, requested)
    }

    fun authorization(): String? {
        val login = if (batch.origin == gitOrigin) remote.auth as Auth.Password else access.credentials(batch) ?: return null
        validLfs(':' !in login.user)
        val plain = (login.user + ":" + String(login.secret)).encodeToByteArray()
        return try {
            "Basic " + Base64.getEncoder().encodeToString(plain)
        } finally {
            plain.fill(0)
        }
    }
}
