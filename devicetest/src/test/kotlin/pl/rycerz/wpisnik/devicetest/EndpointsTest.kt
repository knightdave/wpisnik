package pl.rycerz.wpisnik.devicetest

import org.junit.Assert.assertEquals
import java.util.Base64
import org.junit.Assert.assertThrows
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

    @Test fun sshGateAllowsAnAbsentUserAndRequiresExplicitUsersToBeNonempty() {
        val noUser = "ssh://127.0.0.1:18700/srv/site.git"
        assertNull(Endpoints.refused(listOf(noUser), false))
        val emptyUser = "ssh://@127.0.0.1:18700/srv/site.git"
        assertEquals(emptyUser, Endpoints.refused(listOf(emptyUser), false))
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

    @Test fun invalidCertificatesAreRefusedByFieldName() {
        val fields = mutableMapOf("sshUrl" to ok[0], "httpUrl" to ok[1], "noFilterUrl" to ok[2],
            "caPem" to "invalid test data", "otherCaPem" to "invalid test data")
        fun read() = readConfig(false, 12) { name -> fields[name]?.let { Base64.getEncoder().encodeToString(it.toByteArray()) } }
        assertEquals("invalid certificate in caPem", assertThrows(ConfigRefused::class.java) { read() }.message)
        fields["caPem"] = """-----BEGIN CERTIFICATE-----
MIIBjTCCATOgAwIBAgIUKcn9m/DpcFa2TeoX222fFZLgA+4wCgYIKoZIzj0EAwIw
HDEaMBgGA1UEAwwRU3ludGhldGljIGdhdGUgQ0EwHhcNMjYxMjAzMTUyMTIxWhcN
MzYxMTMwMTUyMTIxWjAcMRowGAYDVQQDDBFTeW50aGV0aWMgZ2F0ZSBDQTBZMBMG
ByqGSM49AgEGCCqGSM49AwEHA0IABHgWG7BtaWTvChUx9vf1E2VftKVFi0K1PIxO
43xex6wuI3uytE4DL7uNI3+uQZ0jzluAZFaf7zFWil/752iNj+SjUzBRMB0GA1Ud
DgQWBBQOFG15xD5SZxCT9AlaoQjdjvCtijAfBgNVHSMEGDAWgBQOFG15xD5SZxCT
9AlaoQjdjvCtijAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0gAMEUCIEd9
fpjQWcRfI51V6wrpFvRyM5qDyFgZIDptnDvqcRAGAiEAljicF9zntcn5vIQ0rc7n
r+T6DKGCD0cGALsi2ViI9W4=
-----END CERTIFICATE-----"""
        assertEquals("invalid certificate in otherCaPem", assertThrows(ConfigRefused::class.java) { read() }.message)
        fields["otherCaPem"] = fields.getValue("caPem")
        assertEquals("expected distinct certificates in caPem and otherCaPem", assertThrows(ConfigRefused::class.java) { read() }.message)
    }

    @Test fun tlsSetupFailuresNameOnlyTheRunCaField() {
        for (failure in listOf(java.security.GeneralSecurityException("provider detail"), java.io.IOException("store detail"))) {
            val refusal = assertThrows(ConfigRefused::class.java) {
                installRunCa("synthetic input") { throw failure }
            }
            assertEquals("could not initialize TLS with caPem", refusal.message)
        }
    }
}
