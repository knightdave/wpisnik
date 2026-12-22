package pl.rycerz.wpisnik.data

import kotlinx.serialization.Serializable
import pl.rycerz.wpisnik.core.git.LfsFailure
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.LfsTarget
import java.net.URI
import java.security.MessageDigest
import java.util.UUID

/** Safe to keep with a stopped post. Never copy a service path, an action URL or a grant. */
@Serializable
data class PhotoRequest(val revision: String, val service: String, val origin: String) {
    internal fun valid() = revision.length == 36 && validOrigin(service) && validOrigin(origin)
}

private fun validOrigin(text: String): Boolean {
    if (text.length !in 9..280) return false
    val uri = try { URI(text) } catch (_: java.net.URISyntaxException) { return false }
    val host = uri.host ?: return false
    return (uri.port == -1 || uri.port in 1..65535) &&
        text == "https://" + host.lowercase() + if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
}

// A new service, even at another path on the same host, invalidates the old sign-in.
// Reconnecting or switching branch retires permissions. A cache rebuild keeps the same connection.
@Serializable
data class PhotoAccess(
    val endpointId: String,
    val service: String,
    // Creation generation of this connection, unchanged by a verified cache replacement.
    val connection: String,
    val storage: Set<String> = emptySet(),
    val allowed: Set<String> = emptySet(),
    val credentialId: String? = null,
    val revision: String,
) {
    /** Never display a URL path, even if a saved grant is malformed. */
    internal fun origins() = allowed.filter(::validOrigin).sorted()

    internal fun request(origin: String): PhotoRequest? =
        PhotoRequest(revision, service, origin).takeIf { it.valid() && (origin == service || origin in storage) }

    internal fun matches(site: Site, batch: LfsTarget) =
        site.address == batch.repository && service == batch.origin && endpointId == site.endpointId(batch.endpoint, connection)
}

internal fun Site.endpointId(endpoint: String, connection: String): String {
    val scope = listOf(connection, address, branch ?: resolvedBranch.orEmpty(), endpoint).joinToString("\u0000")
    return MessageDigest.getInstance("SHA-256").digest(scope.encodeToByteArray()).toHexString()
}

/** Called under the publisher lease. Null actions means discovery, before any batch request. */
internal fun Site.observed(batch: LfsTarget, actions: Set<String>?): PhotoAccess? {
    if (batch.repository != address || !validOrigin(batch.origin) || actions?.any { !validOrigin(it) } == true)
        throw LfsFailure(LfsProblem.Invalid)
    val existing = photoAccess?.takeIf { it.matches(this, batch) }
    val separate = !batch.atGitOrigin()
    // Already stored objects have no actions. They give no evidence of a change of destination.
    val storage = if (actions.isNullOrEmpty()) existing?.storage.orEmpty() else actions - batch.origin
    if (!separate && storage.isEmpty()) return null
    if (existing == null) return PhotoAccess(
        endpointId(batch.endpoint, generation), batch.origin, generation, storage, revision = UUID.randomUUID().toString(),
    )
    if (storage == existing.storage) return existing
    return existing.copy(storage = storage, allowed = existing.allowed.intersect(storage + batch.origin),
        revision = UUID.randomUUID().toString())
}
