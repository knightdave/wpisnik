package pl.rycerz.wpisnik.core.git

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.transport.UserAgent
import org.eclipse.jgit.util.FS
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

class LfsTransportTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(30)
    private val photo = byteArrayOf(1, 0, -1)

    private fun send(remote: RemoteSpec, transfer: GitTransfer, key: KeyPair? = null, fingerprint: String? = null) {
        uploadLfs(remote, "main", tmp.root, FS.DETECTED.newInstance().setUserHome(tmp.root),
            key, HostKeyTrust { it.fingerprint == fingerprint }, LfsAccess(approvedOrigins = { _, _ -> emptySet() }) { it == "127.0.0.1" },
            listOf(photo), Config(), null, transfer, 10_000)
    }

    @Test fun gitOnlySshServerReportsMissingUploadCommand() {
        GitTestServer(tmp.newFolder()).use { server ->
            val key = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
            server.authorize(PublicKeyEntry.toString(key.public))
            val remote = RemoteSpec(server.sshUrl("site"), "main", Auth.SshKey(byteArrayOf()))
            val failure = assertThrows(LfsFailure::class.java) {
                send(remote, GitTransfer(), key, server.hostKeyFingerprint)
            }
            assertEquals(LfsProblem.Missing, failure.problem)
        }
    }

    @Test fun httpsSendsExactPhotoRefusesRedirectAndCancelsAStalledReply() {
        val tls = localTls()
        val previous = HttpsURLConnection.getDefaultSSLSocketFactory()
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = "https://127.0.0.1:${server.address.port}"
        val remote = RemoteSpec("$origin/site.git", "main", Auth.Password("local", "test".toCharArray()))
        val oid = LfsPointer.forUpload(photo)!!.oid
        val actions = """"upload":{"href":"$origin/photo"},"verify":{"href":"$origin/check"}"""
        val batch = """{"objects":[{"oid":"$oid","size":3,"actions":{$actions}}]}""".encodeToByteArray()
        val requests = ConcurrentLinkedQueue<String>()
        val agents = ConcurrentLinkedQueue<String>()
        val uploads = ConcurrentLinkedQueue<ByteArray>()
        val stalled = GitTransfer()
        val release = CountDownLatch(1)
        try {
            server.httpsConfigurator = HttpsConfigurator(tls)
            server.createContext("/") { exchange ->
                exchange.use {
                    val body = it.requestBody.readBytes()
                    requests.add("${it.requestMethod} ${it.requestURI.path}")
                    agents.add(it.requestHeaders.getFirst("User-Agent").orEmpty())
                    when (it.requestURI.path) {
                        "/site.git/info/lfs/objects/batch" -> {
                            it.sendResponseHeaders(200, batch.size.toLong())
                            it.responseBody.write(batch)
                        }
                        "/photo" -> {
                            if (it.requestHeaders.getFirst("Content-Length") == "3") uploads.add(body)
                            it.sendResponseHeaders(201, -1)
                        }
                        "/check" -> {
                            it.responseHeaders.add("Location", "$origin/other")
                            it.sendResponseHeaders(307, -1)
                        }
                        "/stall.git/info/lfs/objects/batch" -> {
                            stalled.cancel()
                            release.await(5, SECONDS)
                        }
                        else -> it.sendResponseHeaders(404, -1)
                    }
                }
            }
            server.start()
            HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
            val failure = assertThrows(LfsFailure::class.java) { send(remote, GitTransfer()) }
            assertEquals(LfsProblem.Invalid, failure.problem)
            assertArrayEquals(photo, uploads.single())
            assertThrows(CancellationException::class.java) {
                send(RemoteSpec("$origin/stall.git", "main", remote.auth), stalled)
            }
            assertEquals(listOf("POST /site.git/info/lfs/objects/batch", "PUT /photo", "POST /check",
                "POST /stall.git/info/lfs/objects/batch"), requests.toList())
            assertEquals(setOf(UserAgent.get()), agents.toSet())
        } finally {
            release.countDown()
            HttpsURLConnection.setDefaultSSLSocketFactory(previous)
            server.stop(0)
        }
    }

    private fun localTls(): SSLContext {
        val file = tmp.root.resolve("loopback.p12")
        val password = UUID.randomUUID().toString()
        val tool = File(System.getProperty("java.home"), "bin/keytool")
        val process = ProcessBuilder(tool.path, "-genkeypair", "-alias", "local", "-keyalg", "EC",
            "-storetype", "PKCS12", "-keystore", file.path, "-storepass:env", "TEST_PASSWORD",
            "-dname", "CN=127.0.0.1", "-ext", "SAN=IP:127.0.0.1", "-noprompt")
            .apply { environment()["TEST_PASSWORD"] = password }.inheritIO().start()
        try {
            check(process.waitFor(10, SECONDS) && process.exitValue() == 0)
        } finally {
            process.destroyForcibly()
        }
        val store = KeyStore.getInstance(file, password.toCharArray())
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(store, password.toCharArray())
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(store)
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
    }
}
