package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.Repository
import java.io.IOException
import java.net.URI
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.time.Instant
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import javax.net.ssl.SSLPeerUnverifiedException

internal class LfsReply(val code: Int, val body: ByteArray)

internal interface LfsWire {
    fun authenticate(): ByteArray
    fun request(method: String, uri: URI, headers: Map<String, String>, body: ByteArray): LfsReply
}

/** One repository, branch and attempt. Never store grants or replies in the outbox. */
internal class LfsUpload(
    private val remote: RemoteSpec,
    private val branch: String,
    private val access: LfsAccess,
    private val wire: LfsWire,
) {
    fun send(photos: Collection<ByteArray>, local: Config, tip: ByteArray?) {
        var renewed = false
        var retried = false
        try {
            validLfs(photos.size in 1..100 && Repository.isValidRefName("refs/heads/$branch") &&
                (remote.branch == null || remote.branch == branch))
            val address = RemoteAddress.parse(remote.url) ?: throw LfsFailure(LfsProblem.Invalid)
            validLfs((address.kind == RemoteAddress.Kind.SSH) == (remote.auth is Auth.SshKey))
            val endpoint = lfsEndpoint(local, tip, address)
            val payloads = photos.associateBy { LfsPointer.forUpload(it) ?: throw LfsFailure(LfsProblem.Invalid) }
            while (true) {
                try {
                    exchange(endpoint, address, payloads)
                    return
                } catch (_: ExpiredGrant) {
                    if (renewed) throw LfsFailure(LfsProblem.Access)
                    renewed = true
                } catch (failure: Exception) {
                    val error = classify(failure)
                    if (error.problem != LfsProblem.Retry || retried) throw error
                    retried = true
                }
            }
        } catch (failure: Exception) {
            throw classify(failure)
        }
    }

    private fun classify(failure: Exception): LfsFailure = when {
        failure is CancellationException -> throw failure
        failure is InterruptedException -> {
            Thread.currentThread().interrupt()
            throw CancellationException()
        }
        failure is LfsFailure -> failure
        failure is ExecutionException && failure.cause is Exception -> classify(failure.cause as Exception)
        // A peer closing the socket during the handshake is also an SSLHandshakeException.
        failure.causeChain().any {
            it is CertificateException || it is CertPathValidatorException || it is SSLPeerUnverifiedException
        } -> LfsFailure(LfsProblem.Trust)
        failure is java.net.URISyntaxException || failure is java.nio.charset.CharacterCodingException ->
            LfsFailure(LfsProblem.Invalid)
        failure is IOException -> LfsFailure(LfsProblem.Retry)
        else -> LfsFailure(LfsProblem.Invalid)
    }

    private fun exchange(endpoint: URI?, address: RemoteAddress, payloads: Map<LfsPointer, ByteArray>) {
        val grant = if (endpoint == null) {
            allowNetwork(address.host)
            val started = Instant.now()
            sshGrant(contact(address.host, address.port) { wire.authenticate() }, started)
        } else null
        val base = endpoint ?: checkNotNull(grant).uri
        val site = LfsSite(remote, access, base)
        site.approve()
        val headers = mutableMapOf("accept" to LFS_JSON, "content-type" to LFS_JSON)
        if (grant != null) headers.putAll(grant.headers)
        else site.authorization()?.let { headers["authorization"] = it }
        val url = URI("$base/objects/batch")
        val request = batchRequest(branch, payloads.keys)
        allowNetwork(url.host)
        grant?.checkTime()
        val started = Instant.now()
        val reply = contact(url.host, url.port) { wire.request("POST", url, headers, request) }
        if (reply.code != 200) {
            if (reply.code == 401 || reply.code == 403) {
                if (grant == null) throw LfsFailure(LfsProblem.Access, site.separateLogin)
                grant.checkTime()
            }
            throw LfsFailure(statusProblem(reply.code, batch = true))
        }
        val objects = batchResponse(reply.body, payloads.keys, started)
        site.approve(objects.flatMap { listOfNotNull(it.upload.uri, it.verify?.uri) })
        for (item in objects) {
            perform(item.upload, "PUT", payloads.getValue(item.pointer))
            item.verify?.let { perform(it, "POST", item.pointer.description().toString().encodeToByteArray()) }
        }
    }

    // Test only the authorized peer of this call. Never carry its signed URL into a stored failure.
    private inline fun <T> contact(host: String, port: Int, call: () -> T): T = try {
        call()
    } catch (e: Exception) {
        if (classify(e).problem == LfsProblem.Retry && access.deniedLocally(host, if (port < 0) 443 else port, e))
            throw LfsFailure(LfsProblem.LocalNetwork)
        throw e
    }

    private fun allowNetwork(host: String) {
        if (!access.network(host)) throw LfsFailure(LfsProblem.LocalNetwork)
    }

    private fun perform(action: LfsAction, method: String, body: ByteArray) {
        val type = if (method == "PUT") "application/octet-stream" else LFS_JSON
        val headers = mapOf("content-type" to type, "accept" to LFS_JSON) + action.headers
        allowNetwork(action.uri.host)
        action.checkTime()
        val reply = contact(action.uri.host, action.uri.port) { wire.request(method, action.uri, headers, body) }
        if (reply.code != 200 && !(method == "PUT" && (reply.code == 201 || reply.code == 204))) {
            action.checkTime()
            throw LfsFailure(statusProblem(reply.code, batch = false))
        }
    }
}
