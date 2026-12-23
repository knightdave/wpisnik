package pl.rycerz.wpisnik.core.git

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.eclipse.jgit.lib.Config
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.security.cert.CertificateException
import java.util.concurrent.ExecutionException
import javax.net.ssl.SSLHandshakeException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException

class LfsUploadTest {
    private val photo = byteArrayOf(3, 0, 7)
    private val pointer = LfsPointer.forUpload(photo)!!
    private val identity = """"oid":"${pointer.oid}","size":3"""
    private val origin = "https://git.example"
    private val endpoint = "$origin/ports.git/info/lfs"
    private val storage = "https://store.example:8443"
    private val destination = RemoteSpec("$origin/ports", null, Auth.Password("user", "secret".toCharArray()))
    private val ssh = RemoteSpec("git@git.example:ports.git", "main", Auth.SshKey(byteArrayOf()))
    private val consent = LfsTarget(destination.url, endpoint, storage)
    private val upload = """"upload":{"href":"$storage/write?signature=temporary","header":{"Authorization":"upload only"}}"""
    private val verify = """"verify":{"href":"$endpoint/check","header":{"X-Lfs-Token":"verify only"}}"""
    private fun batch(actions: String) = """{"objects":[{$identity,"actions":{$actions}}]}"""
    private val present = """{"objects":[{$identity}]}"""

    private class Wire(val respond: (String, URI, Map<String, String>, ByteArray) -> LfsReply) : LfsWire {
        var discovery: () -> ByteArray = { error("unexpected SSH") }
        var requests = 0
        override fun authenticate() = discovery()
        override fun request(method: String, uri: URI, headers: Map<String, String>, body: ByteArray): LfsReply {
            requests++
            return respond(method, uri, headers, body)
        }
    }

    private fun accepted(body: String = "") = LfsReply(200, body.encodeToByteArray())
    private fun Set<LfsTarget>.origins() = { batch: LfsTarget, _: Set<String>? ->
        filter { it.repository == batch.repository && it.endpoint == batch.endpoint }.mapTo(mutableSetOf()) { it.origin }
    }

    private fun send(
        wire: Wire, remote: RemoteSpec = destination, tip: String? = null, local: String = "",
        approvals: Set<LfsTarget> = emptySet(), network: (String) -> Boolean = { true },
    ) = LfsUpload(remote, "main", LfsAccess(approvedOrigins = approvals.origins(), network = network), wire)
        .send(listOf(photo, photo), Config().apply { fromText(local) }, tip?.encodeToByteArray())

    private fun refuses(problem: LfsProblem, call: () -> Unit): LfsFailure =
        assertThrows(LfsFailure::class.java, call).also { assertEquals(problem, it.problem) }

    @Test fun uploadUsesSeparateGrantsAndRestartsAtBatchAfterInterruptedVerification() {
        var saved: ByteArray? = null
        val methods = mutableListOf<String>()
        val wire = Wire { method, uri, headers, bytes ->
            methods += method
            when (uri.path) {
                "/ports.git/info/lfs/objects/batch" -> {
                    assertEquals("$endpoint/objects/batch", uri.toString())
                    assertTrue(headers.getValue("authorization").startsWith("Basic "))
                    val request = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                    assertEquals("upload", request.getValue("operation").jsonPrimitive.content)
                    assertEquals("refs/heads/main", request.getValue("ref").jsonObject.getValue("name").jsonPrimitive.content)
                    assertEquals("basic", request.getValue("transfers").jsonArray.single().jsonPrimitive.content)
                    assertEquals(Json.parseToJsonElement("{$identity}"), request.getValue("objects").jsonArray.single())
                    val chunked = upload.replace("{\"Authorization\"", "{\"Transfer-Encoding\":\"chunked\",\"Authorization\"")
                    accepted(if (saved == null) batch("$chunked,$verify") else present)
                }
                "/write" -> {
                    assertEquals("signature=temporary", uri.rawQuery)
                    assertFalse("transfer-encoding" in headers)
                    assertEquals("upload only", headers["authorization"])
                    assertFalse("x-lfs-token" in headers)
                    saved = bytes.copyOf()
                    accepted()
                }
                "/ports.git/info/lfs/check" -> {
                    assertEquals("verify only", headers["x-lfs-token"])
                    assertFalse("authorization" in headers)
                    assertEquals(Json.parseToJsonElement("{$identity}"), Json.parseToJsonElement(bytes.decodeToString()))
                    throw SocketTimeoutException()
                }
                else -> error("unexpected request")
            }
        }
        send(wire, approvals = setOf(consent))
        assertEquals(listOf("POST", "PUT", "POST", "POST"), methods)
        assertArrayEquals(photo, saved)
    }

    @Test fun configurationHasLocalPrecedenceAndCannotAuthorizeOtherOrigins() {
        val wire = Wire { _, uri, _, _ ->
            assertEquals("/local/objects/batch", uri.path)
            accepted(present)
        }
        val foreign = "[lfs]\n pushurl = $storage/lfs\n"
        send(wire, tip = foreign, local = "[lfs]\n url = $origin/other\n[remote \"origin\"]\n lfspushurl = $origin/local\n")
        send(wire, tip = "[include]\n path = /ignored\n[remote \"origin\"]\n lfspushurl = $storage/ignored\n lfsurl = $origin/local\n")
        val missing = refuses(LfsProblem.Consent) { send(wire, tip = foreign, approvals = setOf(consent)) }
        assertEquals(LfsTarget(destination.url, "$storage/lfs", storage), missing.target)
        for (invalid in listOf("http://git.example", "$origin/../other", "$origin/%2e%2E", "$origin/a%2fb",
            "$origin/path?token=x", "https://user@git.example", "$origin:70000", "$origin//else")) {
            refuses(LfsProblem.Invalid) { send(wire, tip = "[lfs]\nurl = $invalid\n") }
        }
        assertEquals(2, wire.requests)
    }

    @Test fun onlyAnApprovedSeparateBatchCanAskForItsOwnSignIn() {
        val batch = LfsTarget(destination.url, "$storage/lfs", storage)
        val tip = "[lfs]\nurl = ${batch.endpoint}\n".encodeToByteArray()
        val credentials = Auth.Password("photos", "token".toCharArray())
        val access = LfsAccess(approvedOrigins = setOf(batch).origins(), credentials = {
            assertEquals(batch, it)
            credentials
        }) { true }
        val refused = Wire { _, _, headers, _ ->
            assertEquals("Basic cGhvdG9zOnRva2Vu", headers["authorization"])
            LfsReply(401, byteArrayOf())
        }
        val failure = refuses(LfsProblem.Access) {
            LfsUpload(destination, "main", access, refused).send(listOf(photo), Config(), tip)
        }
        assertEquals(batch, failure.target)
        assertTrue(credentials.secret.all { it == '\u0000' })
        assertEquals("secret", String((destination.auth as Auth.Password).secret))

        val denied = Wire { _, _, _, _ -> LfsReply(403, byteArrayOf()) }
        assertEquals(null, refuses(LfsProblem.Access) { send(denied) }.target)
        val action = Wire { _, uri, _, _ ->
            if (uri.path.endsWith("/batch")) accepted(batch(upload)) else LfsReply(401, byteArrayOf())
        }
        assertEquals(null, refuses(LfsProblem.Access) { send(action, approvals = setOf(consent)) }.target)
    }

    @Test fun validateEveryActionAndRecheckAccessBeforeSendingAnyBytes() {
        val wire = Wire { _, _, _, _ -> accepted(batch("$upload,$verify")) }
        for (wrong in listOf(consent.copy(repository = "$origin/other"), consent.copy(endpoint = "$origin/else"),
            consent.copy(origin = "https://store.example"))) {
            assertEquals(consent, refuses(LfsProblem.Consent) { send(wire, approvals = setOf(wrong)) }.target)
        }
        refuses(LfsProblem.LocalNetwork) { send(wire, approvals = setOf(consent)) { it != "store.example" } }
        assertEquals(4, wire.requests)
        for (bad in listOf("Host", "Cookie", "Content-Length", "bad name", "Transfer-Encoding", "Proxy-Authorization")) {
            val invalid = Wire { _, _, _, _ -> accepted(batch("$upload,$verify".replace("X-Lfs-Token", bad))) }
            refuses(LfsProblem.Invalid) { send(invalid, approvals = setOf(consent)) }
            assertEquals(1, invalid.requests)
        }
    }

    @Test fun sshDiscoveryRequiresConsentAndOneRenewalReplacesTheOldGrant() {
        val wire = Wire { _, _, headers, _ ->
            assertEquals("second", headers["authorization"])
            accepted(present)
        }
        fun grant(token: String, seconds: Int) =
            """{"href":"$endpoint","header":{"Authorization":"$token"},"expires_in":$seconds}""".encodeToByteArray()
        wire.discovery = { grant("first", 300) }
        val target = LfsTarget(ssh.url, endpoint, origin)
        assertEquals(target, refuses(LfsProblem.Consent) { send(wire, ssh) }.target)
        var calls = 0
        wire.discovery = { if (++calls == 1) grant("first", -1) else grant("second", 300) }
        send(wire, ssh, approvals = setOf(target))
        assertEquals(2, calls)
        wire.discovery = { calls++; grant("expired", -1) }
        refuses(LfsProblem.Access) { send(wire, ssh, approvals = setOf(target)) }
        assertEquals(4, calls)
        assertEquals(1, wire.requests)
        val invalid = grant("invalid", 60).decodeToString().replace("60}", "2147483648}")
        wire.discovery = { invalid.encodeToByteArray() }
        refuses(LfsProblem.Invalid) { send(wire, ssh, approvals = setOf(target)) }
    }

    @Test fun expirationFollowsTheServerOffsetAndUsesNonzeroRelativeTimeFirst() {
        val old = """"expires_at":"2000-01-01T10:00:00+01:00""""
        val future = """"expires_at":"2100-01-01T10:00:00+01:00""""
        val unset = """"expires_at":"0001-01-01T00:00:00Z""""
        fun attempt(expiry: String) {
            val action = upload.dropLast(1) + ",$expiry}"
            val wire = Wire { _, uri, _, _ -> if (uri.path == "/write") accepted() else accepted(batch(action)) }
            send(wire, approvals = setOf(consent))
            assertEquals(2, wire.requests)
        }
        attempt(future)
        attempt("$old,\"expires_in\":300")
        attempt(unset)
        attempt("\"expires_in\":0")
        refuses(LfsProblem.Access) { attempt("$old,\"expires_in\":0") }
        refuses(LfsProblem.Access) { attempt(old) }
    }

    @Test fun missingServiceIsSpecificToDiscoveryAndBatch() {
        fun status(code: Int) = LfsReply(code, byteArrayOf())
        for ((code, problem) in mapOf(302 to LfsProblem.Invalid, 401 to LfsProblem.Access, 403 to LfsProblem.Access,
            404 to LfsProblem.Missing, 410 to LfsProblem.Missing, 501 to LfsProblem.Missing,
            408 to LfsProblem.Retry, 429 to LfsProblem.Retry, 503 to LfsProblem.Retry)) {
            val wire = Wire { _, _, _, _ -> status(code) }
            refuses(problem) { send(wire) }
            assertEquals(if (problem == LfsProblem.Retry) 2 else 1, wire.requests)
        }
        val verifyFailure = Wire { _, uri, _, _ ->
            when (uri.path) {
                "/ports.git/info/lfs/check" -> status(404)
                "/write" -> accepted()
                else -> accepted(batch("$upload,$verify"))
            }
        }
        refuses(LfsProblem.Invalid) { send(verifyFailure, approvals = setOf(consent)) }
        assertEquals(3, verifyFailure.requests)
        val pending = Wire { _, uri, _, _ ->
            if (uri.path.endsWith("/check")) status(202)
            else if (uri.path == "/write") accepted() else accepted(batch("$upload,$verify"))
        }
        refuses(LfsProblem.Invalid) { send(pending, approvals = setOf(consent)) }
        assertEquals(LfsProblem.Missing, sshProblem(127, ""))
        assertEquals(LfsProblem.Missing, sshProblem(1, "Unknown command: git-lfs-authenticate"))
        assertEquals(LfsProblem.Missing, sshProblem(128, "fatal: unrecognized command 'git-lfs-authenticate 'repo' upload'"))
        assertEquals(LfsProblem.Missing, sshProblem(1, "FATAL: unknown git/gitolite command: 'git-lfs-authenticate repo upload'"))
        assertEquals(LfsProblem.Access, sshProblem(1, "FATAL: unknown git/gitolite command: 'other git-lfs-authenticate'"))
        assertEquals(LfsProblem.Access, sshProblem(1, "Unknown command: git-lfs-authenticate-extra"))
        assertEquals(LfsProblem.Missing, sshProblem(1, "Forgejo: Unknown git command\n"))
        assertEquals(LfsProblem.Access, sshProblem(1, "Forgejo: Permission denied"))
        assertEquals(LfsProblem.Access, sshProblem(1, "Permission denied"))
        assertThrows(CancellationException::class.java) { send(Wire { _, _, _, _ -> throw CancellationException() }) }
    }

    @Test fun distinguishVerificationFailuresFromInterruptedTransport() {
        val untrusted = SSLHandshakeException("certificate").apply { initCause(CertificateException()) }
        val mismatch = Wire { _, _, _, _ -> throw untrusted }
        refuses(LfsProblem.Trust) { send(mismatch) }
        assertEquals(1, mismatch.requests)
        val lost = SSLHandshakeException("connection closed").apply { initCause(java.io.EOFException()) }
        for (error in listOf(lost, ExecutionException(java.io.IOException()))) {
            val wire = Wire { _, _, _, _ -> throw error }
            refuses(LfsProblem.Retry) { send(wire) }
            assertEquals(2, wire.requests)
        }
    }

    @Test fun malformedCorrespondenceNeverCountsAsAnExistingObject() {
        for (wrong in listOf("{}", present.replace("3}", "4}"), present.replace(pointer.oid, "0".repeat(64)),
            """{"objects":[{$identity},{$identity}]}""", """{"objects":[]}""",
            """{"objects":[{$identity,"error":{"code":404}}]}""",
            """{"transfer":"custom","objects":[{$identity}]}""", batch(verify), batch(""),
            present.replace("3}", """3,"authenticated":"true"}"""),
            present.replace("3}", """3,"size":3}"""),
            batch(""""upload":null"""), batch(upload.replace("https:", "http:")))) {
            val wire = Wire { _, _, _, _ -> accepted(wrong) }
            refuses(LfsProblem.Invalid) { send(wire) }
            assertEquals(1, wire.requests)
        }
    }
}
