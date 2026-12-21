package pl.rycerz.wpisnik.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.RemoteAddress
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class LocalNetworkTest {
    @Test fun onlyPrivateLiteralsAndLocalNamesCanAskBeforeConnecting() {
        for (host in listOf("10.0.2.2", "172.16.0.1", "172.31.255.255", "192.168.11.7", "169.254.0.1",
            "git.LOCAL.", "blog.local")) assertTrue(host, localHost(host))
        for (host in listOf("0.0.0.0", "127.0.0.1", "224.1.1.1", "172.15.0.1", "172.32.0.1",
            "192.168.300.2", "10.1", "10.0.0.1.example", "git.local.example", "git..local",
            "localhost", "local", "example.org", "fd00::1")) assertFalse(host, localHost(host))
    }

    @Test fun aFailedConnectionNeedsEvidenceOfAPrivateDestination() {
        val site = checkNotNull(RemoteAddress.parse("https://git.example/site"))
        val failed = GitError.NoConnection(ConnectException())
        fun failedAt(endpoint: String) = GitError.NoConnection(
            ConnectException("failed to connect to git.example/$endpoint (port 443) after 10000ms"),
        )
        val lan = InetAddress.getByName("192.168.1.3")
        val public = InetAddress.getByName("192.0.2.1")
        val mixed = arrayOf(public, lan)
        assertFalse(site.failedLocally(failed) { mixed })
        assertFalse(site.failedLocally(failedAt("192.0.2.1")) { mixed })
        assertTrue(site.failedLocally(failedAt("192.168.1.3")) { mixed })
        for (ip in listOf("10.0.0.8", "169.254.1.3", "fc00::2", "fd00::1", "fe80::a")) {
            assertTrue(ip, site.failedLocally(failed) { arrayOf(InetAddress.getByName(ip)) })
        }
        for (ip in listOf("0.0.0.0", "::", "::1", "127.0.0.1", "ff02::1", "2001:db8::1")) {
            assertFalse(ip, site.failedLocally(failed) { arrayOf(InetAddress.getByName(ip)) })
        }
        assertFalse(site.failedLocally(failed) { throw UnknownHostException() })
        assertFalse(site.failedLocally(GitError.NoConnection(SocketTimeoutException())) { arrayOf(public) })
        for (error in listOf(GitError.NoConnection(UnknownHostException()), GitError.AuthRefused(null),
            GitError.NoSuchRepository(null), GitError.NoConnection(null))) {
            assertFalse(site.failedLocally(error) { error("No endpoint to classify") })
        }
    }
}
