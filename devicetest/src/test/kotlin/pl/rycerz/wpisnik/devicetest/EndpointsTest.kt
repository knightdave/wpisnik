package pl.rycerz.wpisnik.devicetest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EndpointsTest {
    private val ok = listOf(
        "ssh://me@127.0.0.1:18700/srv/site.git",
        "https://127.0.0.1:18701/site.git",
        "https://127.0.0.1:18739/site.git",
    )

    @Test fun loopbackGateEndpointsPass() {
        assertNull(Endpoints.refused(ok, onEmulator = false))
        assertNull(Endpoints.refused(ok.map { it.replace("127.0.0.1", "10.0.2.2") }, onEmulator = true))
    }

    @Test fun everythingElseIsRefused() {
        for (url in listOf(
            "https://10.0.2.2:18701/site.git",
            "https://192.168.1.5:18701/site.git",
            "https://example.invalid:18701/x.git",
            "http://127.0.0.1:18701/site.git",
            "https://127.0.0.1:443/site.git",
            "https://127.0.0.1:18699/site.git",
            "https://127.0.0.1:18740/site.git",
            "https://127.0.0.1/site.git",
            "https://gate:pw@127.0.0.1:18701/site.git",
            "https://@127.0.0.1:18701/site.git",
            "file:///data/x.git",
            "ssh://me@127.0.0.1.example.invalid:18700/x.git",
            "ssh://127.0.0.1:18700@other.invalid:18700/x.git",
            "https://127.0.0.1:18701/%xx",
            "not a url",
        )) {
            assertEquals(url, Endpoints.refused(ok + url + "another invalid URL", onEmulator = false))
        }
    }
}
