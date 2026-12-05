package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.transport.URIish
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RemoteAddressTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun scpAddressIsSshOnPort22() {
        assertEquals(
            RemoteAddress("git@git.example.invalid:ola/blog.git", RemoteAddress.Kind.SSH, "git.example.invalid", 22, "blog"),
            RemoteAddress.parse("  git@git.example.invalid:ola/blog.git \n"),
        )
    }

    @Test fun otherForms() {
        assertEquals(
            RemoteAddress("ssh://git@git.example.invalid:2222/srv/blog.git", RemoteAddress.Kind.SSH, "git.example.invalid", 2222, "blog"),
            RemoteAddress.parse("ssh://git@git.example.invalid:2222/srv/blog.git"),
        )
        assertEquals(
            RemoteAddress("https://git.example.invalid/ola/blog.git", RemoteAddress.Kind.HTTPS, "git.example.invalid", 443, "blog"),
            RemoteAddress.parse("https://git.example.invalid/ola/blog.git"),
        )
        assertEquals("blog", RemoteAddress.parse("https://git.example.invalid/ola/blog/")?.name)
        assertEquals("blog", RemoteAddress.parse("https://git.example.invalid/ola/blog.git/")?.name)
        assertRefused(
            "", "blog", "git@git.example.invalid", "http://git.example.invalid/x.git", "git://git.example.invalid/x.git",
            "file:///srv/x.git", "/srv/x.git", "ola/blog.git", "git@git.example.invalid:",
            "https://git.example.invalid", "https://git.example.invalid/", "git@git.example.invalid:ola/my blog.git",
        )
    }

    @Test fun httpsAddressesAgreeWithTheHttpConnectionFactory() {
        val auth = Auth.Password("fixture", "disposable".toCharArray())
        val trust = HostKeyTrust { error("open must not connect") }
        val untouched = File(tmp.root, "not-created")
        for (url in listOf("https://git.example.invalid/notes{draft}.git", "https://git..invalid/blog.git")) {
            assertThrows(IllegalArgumentException::class.java) {
                Publishers.open(untouched, RemoteSpec(url, null, auth), trust).close()
            }
            assertFalse(untouched.exists())
            assertNull(RemoteAddress.parse(url))
        }
        val valid = "https://git.example.invalid/notes@2026.git"
        assertEquals("notes@2026", RemoteAddress.parse(valid)?.name)
        Publishers.open(tmp.newFolder(), RemoteSpec(valid, null, auth), trust).close()
    }

    @Test fun remoteHelperAddressesAreRefusedBeforeCreatingACache() {
        val url = "fixture::project/site.git"
        val auth = Auth.SshKey(SshKeys.generateEd25519("fixture").privateKey)
        val trust = HostKeyTrust { error("open must not connect") }
        val cache = File(tmp.root, "not-created")
        assertRefused(url)
        assertThrows(IllegalArgumentException::class.java) {
            Publishers.open(cache, RemoteSpec(url, null, auth), trust).close()
        }
        assertFalse(cache.exists())
        for (scp in listOf("fixture:22/site.git", "fixture:notes::draft/site.git", "git@fixture::project/site.git")) {
            assertEquals(RemoteAddress.Kind.SSH, RemoteAddress.parse(scp)?.kind)
            Publishers.open(tmp.newFolder(), RemoteSpec(scp, null, auth), trust).close()
        }
    }

    @Test fun remoteNamesMustRoundTripThroughTheGitCache() {
        val auth = Auth.Password("fixture", "disposable".toCharArray())
        val trust = HostKeyTrust { error("open must not connect") }
        val cache = File(tmp.root, "not-created")
        for (unpaired in listOf('\uD83D', '\uDE00')) {
            val url = "https://git.example.invalid/odd${unpaired}.git"
            assertRefused(url)
            assertThrows(IllegalArgumentException::class.java) {
                Publishers.open(cache, RemoteSpec(url, null, auth), trust).close()
            }
            assertFalse(cache.exists())
        }
        val name = "notes-\uD83D\uDE00"
        val url = "https://git.example.invalid/$name.git"
        assertEquals(name, RemoteAddress.parse(url)?.name)
        val spec = RemoteSpec(url, null, auth)
        repeat(2) { Publishers.open(cache, spec, trust).close() }
    }

    @Test fun secretsAndExtraPartsAreRefused() {
        assertRefused(
            "https://SENTINELtoken@git.example.invalid/x.git", "https://ola@git.example.invalid/x.git",
            "https://ola:SENTINEL@git.example.invalid/x.git", "https://git.example.invalid/x.git?private_token=SENTINEL",
            "https://git.example.invalid/x.git#SENTINEL", "ssh://git:SENTINEL@git.example.invalid/x.git",
            "git:SENTINEL@git.example.invalid:x.git", "ssh://git@git.example.invalid/x.git?SENTINEL=1",
            "git@git.example.invalid:x.git#SENTINEL", "ssh://git%3ASENTINEL@git.example.invalid/x.git",
            "git%3ASENTINEL@git.example.invalid:x.git", "https://%53ENTINEL@git.example.invalid/x.git",
            "git@git.example.invalid:x\u0007.git", "ssh://git@git.example.invalid/x\u0000.git",
            "https://git.example.invalid/x\u007F.git", "git@git.example.invalid:ola/blog\u0085x.git",
            "https://git.example.invalid/x\u2028.git", "ssh://git@git.example.invalid/x\u2029.git",
            "https://git.example.invalid/x\u00A0y.git", "git@git.example.invalid:x\ty.git",
        )
    }

    @Test fun decodedControlsAndAmbiguousAuthoritiesAreRefused() {
        assertRefused(
            "ssh://git@git.example.invalid/x%0A.git", "ssh://git@git.ex%61mple.invalid/x.git",
            "https://git.example.invalid/x%2F..%2Fy.git", "git@git.example.invalid:x%00.git",
            "ssh://a@b@git.example.invalid/x.git", "a@b@git.example.invalid:x.git", "ssh://git@[::1]/x.git",
            "ssh://git@git.example.invalid:65536/x.git", "ssh://git@git.example.invalid:0/x.git",
            "ssh://git@git.example.invalid:/x.git", "ssh://git@git.example.invalid:+22/x.git",
            "https://git.example.invalid:\u0661/x.git", "ssh://@git.example.invalid/x.git",
            "-oProxyCommand=x:y.git", "ssh://git@-oProxyCommand=x/y.git", "git@.git.example.invalid:x.git",
            "ssh://git@git.example.invalid", "ssh://git.example.invalid/~ola/blog.git",
            "ssh://git.example.invalid/C:/blog.git", "https://git.example.invalid/~ola/blog.git",
        )
    }

    @Test fun fullUrisMatchTheTransport() {
        for ((text, user, path) in listOf(
            Triple("ssh://git@git.example.invalid:2222/srv/blog.git", "git", "/srv/blog.git"),
            Triple("ssh://git.example.invalid/srv/blog.git", null, "/srv/blog.git"),
            Triple("https://git.example.invalid:8443/ola/blog.git", null, "/ola/blog.git"),
            Triple("ssh://ops._-@127.0.0.1:65535/srv/blog.git", "ops._-", "/srv/blog.git"),
            Triple("https://127.0.0.1:1/ola/blog.git", null, "/ola/blog.git"),
        )) {
            val address = requireNotNull(RemoteAddress.parse(text))
            val uri = URIish(address.url)
            val defaultPort = if (address.kind == RemoteAddress.Kind.SSH) 22 else 443
            assertEquals(address.host, uri.host)
            assertEquals(address.port, if (uri.port > 0) uri.port else defaultPort)
            assertEquals(user, uri.user)
            assertEquals(path, uri.path)
            assertEquals(text.substringBefore(':'), uri.scheme)
            assertNull(uri.pass)
        }
    }

    @Test fun scpAddressMatchesTheTransport() {
        for ((text, user, path) in listOf(
            Triple("git@git.example.invalid:ola/blog.git", "git", "ola/blog.git"),
            Triple("git.example.invalid:blog.git", null, "blog.git"),
            Triple("deploy@git.example.invalid:/srv/git/blog.git", "deploy", "/srv/git/blog.git"),
            Triple("git@git.example.invalid:22/blog.git", "git", "22/blog.git"), // A path, not a port.
        )) {
            val address = requireNotNull(RemoteAddress.parse(text))
            val uri = URIish(address.url)
            assertEquals(RemoteAddress.Kind.SSH, address.kind)
            assertEquals(address.host, uri.host)
            assertEquals(22, address.port)
            assertEquals(-1, uri.port)
            assertEquals(user, uri.user)
            assertEquals(path, uri.path)
            assertNull(uri.scheme)
            assertNull(uri.pass)
        }
    }

    @Test fun publisherPairsScpAddressWithSshKey() {
        val key = Auth.SshKey(SshKeys.generateEd25519("fixture").privateKey)
        val password = Auth.Password("fixture", "disposable".toCharArray())
        val trust = HostKeyTrust { error("open must not connect") }
        val scp = "git@git.example.invalid:ola/site.git"
        val https = "https://git.example.invalid/x.git"
        val http = "http://127.0.0.1:12345/x.git"
        val cache = tmp.newFolder()
        Publishers.open(cache, RemoteSpec("  $scp \n", null, key), trust).close()
        Publishers.open(cache, RemoteSpec(scp, null, key), trust).close()
        for (url in listOf(https, http)) {
            Publishers.open(tmp.newFolder(), RemoteSpec(url, null, password), trust).close()
        }
        val untouched = File(tmp.root, "not-created")
        val refused = listOf(
            scp to password, https to key, http to key,
            "https://ola:SENTINEL@git.example.invalid/x.git" to password,
            "https://SENTINEL@git.example.invalid/x.git" to password,
            "https://git.example.invalid/x.git?SENTINEL=1" to password,
            "https://git.example.invalid/x.git#SENTINEL" to password,
            "ssh://git:SENTINEL@git.example.invalid/x.git" to key,
            "ssh://git%3ASENTINEL@git.example.invalid/x.git" to key,
            "git:SENTINEL@git.example.invalid:x.git" to key,
            "ssh://git.example.invalid:/x.git" to key,
            "http://fixture:SENTINEL@127.0.0.1:12345/x.git" to password,
            "$http?SENTINEL=1" to password, "$http#SENTINEL" to password,
            "file:///srv/x.git" to password,
        )
        for ((index, spec) in refused.withIndex()) {
            val (url, auth) = spec
            val error = assertThrows("case $index", IllegalArgumentException::class.java) {
                Publishers.open(untouched, RemoteSpec(url, null, auth), trust).close()
            }
            assertFalse("case $index echoed the address", error.message.orEmpty().contains(url))
            assertFalse("case $index echoed the marker", error.message.orEmpty().contains("SENTINEL"))
            assertFalse("case $index created a cache", untouched.exists())
            assertNull("case $index retained a parser exception", error.cause)
        }
    }

    private fun assertRefused(vararg texts: String) {
        texts.forEachIndexed { index, text ->
            // Avoid including an invalid address even if the assertion fails.
            assertFalse("case $index accepted an invalid address", RemoteAddress.parse(text) != null)
        }
    }
}
