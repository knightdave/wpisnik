package pl.rycerz.wpisnik.data

import kotlinx.serialization.Serializable
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.Submodule

/** A confirmed repository at a single site-relative path. [tip] is what the branch offered at setup. */
@Serializable
data class ChildRepository internal constructor(
    val path: String,
    val declaredUrl: String,
    val declaredBranch: String?,
    val address: String,
    val requestedBranch: String?,
    val branch: String,
    val pin: String,
    val tip: String,
    val generation: String,
    val credentialId: String,
    val fingerprint: String?,
) {
    internal fun contains(file: String) = file == path || file.startsWith("$path/")

    internal fun matches(module: Submodule): Boolean = module.path == path && module.pin == pin &&
        module.url == declaredUrl && module.branch == declaredBranch && (declaredBranch == null || branch == declaredBranch) &&
        module.destination(address).url == address

    internal fun binding(site: Site): ByteArray = listOf(
        "wpisnik/child/v1", credentialId, generation, site.address, site.branch ?: site.resolvedBranch.orEmpty(),
        path, declaredUrl, declaredBranch.orEmpty(), address, requestedBranch.orEmpty(), branch, fingerprint.orEmpty(),
    ).joinToString("\u0000").encodeToByteArray(throwOnInvalidSequence = true)

    internal fun trust(current: HostKeyTrust) = HostKeyTrust { offer ->
        current.accept(offer) && fingerprint == offer.fingerprint
    }
}

internal fun Site.childFor(path: String) = children.singleOrNull { it.contains(path) }

/** The immutable choice confirmed by the writer before connecting. */
internal class ChildRequest(
    val parent: Site,
    val module: Submodule,
    val remote: RemoteAddress,
    val useSiteAccess: Boolean,
) {
    val saved = parent.childFor(module.path)
    val branch = module.branch ?: saved?.takeIf {
        it.address == remote.url && it.declaredUrl == module.url && it.declaredBranch == null
    }?.branch

    init {
        require(module.destination(remote.url) == remote)
        require(!useSiteAccess || RemoteAddress.parse(parent.address)?.canShareAccessWith(remote) == true)
    }
}
