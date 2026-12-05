package pl.rycerz.wpisnik.devicetest

import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SetupAndReadScenario {
    private val args get() = InstrumentationRegistry.getArguments()
    private val ui by lazy { AppDriver(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())) }

    private fun phase(name: String, checks: CheckLog.() -> Unit) {
        val nonce = args.getString("nonce")?.takeIf { it.matches(Regex("[0-9A-Za-z-]{1,64}")) } ?: "invalid"
        val log = CheckLog { Log.i("WpisnikCheck", it) }
        log.line("WPISNIK-START scenario-$name pid=${Process.myPid()} nonce=$nonce")
        log.checks()
        log.done()
        assertEquals("failed checks in $name", log.total, log.passed)
    }

    private fun freshLaunch() {
        check(ui.sh("am force-stop $APP_PACKAGE").isBlank())
        ui.launch()
    }

    private fun searchOne() {
        ui.tapDesc("Search")
        ui.typeInto("home-query", "Post 07")
        check(ui.await(10_000) { ui.rowTitles() == listOf("Post 07") })
    }

    @Test fun key() = phase("key") {
        check(1, "add-site-shown") {
            freshLaunch()
            ui.waitText("Add your site", 20_000)
            "setup form visible"
        }
        check(2, "key-card") {
            ui.typeInto("address-field", requireNotNull(args.getString("address")))
            ui.waitText("This phone's public key")
            val line = ui.waitResText("public-key")
            require(line.matches(Regex("ssh-ed25519 [A-Za-z0-9+/]+=* wpisnik"))) { "invalid public key display" }
            line("WPISNIK-PUBKEY $line")
            "public key visible"
        }
        check(3, "trust-dialog") {
            ui.tap("Connect")
            ui.waitText("Trust this server?", 60_000)
            require(ui.waitResText("fingerprint") == requireNotNull(args.getString("hostFp"))) { "wrong fingerprint" }
            ui.tap("Trust")
            "server fingerprint verified"
        }
        check(4, "key-not-known") {
            require(ui.waitResText("outcome", 60_000).startsWith("The server does not know this key yet."))
            "key authorization requested"
        }
    }

    @Test fun read() = phase("read") {
        check(1, "no-second-dialog") {
            freshLaunch()
            ui.typeInto("address-field", requireNotNull(args.getString("address")))
            ui.waitResText("public-key")
            ui.tap("Connect")
            require(ui.await(120_000) {
                check(!ui.hasText("Trust this server?")) { "unexpected repeated trust prompt" }
                ui.hasText("Where posts go")
            })
            "folder selection visible"
        }
        check(2, "folders") {
            val count = requireNotNull(args.getString("posts")).toInt()
            ui.waitText("src/content/post, $count posts")
            "fixture post count matched"
        }
        check(3, "preview") {
            val lines = ui.waitResText("preview").lines()
            require(lines.first().startsWith("src/content/post/") && lines.drop(1).any { it.startsWith("title: ") })
            "preview path and front matter visible"
        }
        check(4, "home-list") {
            ui.tap("Done")
            ui.waitResText("post-row", 20_000)
            require(ui.rowTitles().firstOrNull() == "Post 12")
            require(ui.scrollUntil("Post 01"))
            "newest and oldest posts visible"
        }
        check(5, "search") {
            searchOne()
            "single matching row"
        }
        check(6, "home-after-restart") {
            val failure = restartApp(ui::sh, ui::launch)
            require(failure == null) { "restart: $failure" }
            ui.waitText("Post 12", 10_000)
            require(!ui.hasText("Add your site"))
            "saved site reopened"
        }
    }

    @Test fun offline() = phase("offline") {
        check(1, "home-offline") {
            freshLaunch()
            ui.waitText("Post 12", 10_000)
            require(!ui.hasText("Add your site"))
            require(!ui.await(15_000) { ui.hasRes("home-problem") })
            "cached Home shown without a problem banner"
        }
        check(2, "search-offline") {
            searchOne()
            "cached search returned one post"
        }
    }
}
