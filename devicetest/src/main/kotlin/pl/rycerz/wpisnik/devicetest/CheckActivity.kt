package pl.rycerz.wpisnik.devicetest

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.StrictMode
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.net.URI
import java.security.GeneralSecurityException
import java.security.cert.CertificateException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import pl.rycerz.wpisnik.core.git.SshKeys

private const val TAG = "WpisnikCheck"
private val logToken = Regex("[0-9A-Za-z-]{1,64}")

class CheckActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        System.setProperty("user.home", File(filesDir, "home").apply { mkdirs() }.path)
        val listener = Executors.newSingleThreadExecutor()
        val previousPolicy = StrictMode.getVmPolicy()
        val nonSdk = AtomicInteger()
        val launch = intent
        val phase = launch.getStringExtra("phase")?.let { it.takeIf(logToken::matches) ?: "invalid" } ?: "missing"
        val nonce = launch.getStringExtra("nonce")?.takeIf(logToken::matches) ?: "invalid"
        lateinit var output: TextView
        val log = CheckLog { line ->
            Log.i(TAG, line)
            runOnUiThread { output.append("$line\n") }
        }
        // If setting up the view triggers a violation, its listener must wait for START.
        synchronized(log) {
            StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder()
                .detectNonSdkApiUsage()
                .penaltyListener(listener) { violation ->
                    synchronized(log) {
                        log.line("WPISNIK-NONSDK ${violation.message.orEmpty().replace('\n', ' ')}")
                        nonSdk.incrementAndGet()
                    }
                }
                .build())
            output = TextView(this)
            setContentView(ScrollView(this).apply { addView(output) })
            log.line("WPISNIK-START $phase pid=${Process.myPid()} nonce=$nonce")
        }

        // The driver force-stops the process between phases. Keep the work and listener on
        // different threads so that waiting for the listener's barrier cannot deadlock.
        thread(name = "wpisnik-check") {
            fun drainListener() {
                StrictMode.setVmPolicy(previousPolicy)
                listener.submit {}.get(10, SECONDS)
            }
            try {
                val completed = when (phase) {
                    "keygen" -> {
                        keygen(log)
                        drainListener()
                        true
                    }
                    "run" -> runGate(launch, log, nonSdk, ::drainListener)
                    else -> {
                        log.line("WPISNIK-CHECK 0 FAIL phase: unknown phase $phase")
                        false
                    }
                }
                if (completed) {
                    log.done()
                } else {
                    drainListener()
                    log.line("WPISNIK-DONE 0/1")
                }
            } finally {
                StrictMode.setVmPolicy(previousPolicy)
                listener.shutdown()
            }
        }
    }

    private fun keygen(log: CheckLog) {
        log.check(1, "keygen") {
            val key = SshKeys.generateEd25519("wpisnik-devicetest")
            check(KeyVault(File(filesDir, "ssh-key.enc")).store(key.privateKey)) { "could not store SSH key" }
            log.line("WPISNIK-PUBKEY ${key.publicLine}")
            "stored encrypted SSH key"
        }
    }

    private fun runGate(launch: Intent, log: CheckLog, nonSdk: AtomicInteger, drainListener: () -> Unit): Boolean {
        val config = try {
            readConfig(Build.HARDWARE in setOf("ranchu", "goldfish"), launch.getIntExtra("posts", 0), launch::getStringExtra)
                .also {
                    try {
                        Tls.useOnly(checkNotNull(it.caPem))
                    } catch (_: GeneralSecurityException) {
                        throw ConfigRefused("could not initialize TLS")
                    } catch (_: IOException) {
                        throw ConfigRefused("could not initialize TLS")
                    }
                }
        } catch (failure: ConfigRefused) {
            log.line("WPISNIK-CHECK 0 FAIL config: ${failure.message}")
            return false
        }
        val work = File(filesDir, "gate")
        if (!work.deleteRecursively()) {
            log.line("WPISNIK-CHECK 0 FAIL setup: could not clear gate directory")
            return false
        }

        var key = ByteArray(0)
        log.check(1, "key-after-restart") {
            val stored = checkNotNull(KeyVault(File(filesDir, "ssh-key.enc")).load()) { "could not load SSH key" }
            val imported = SshKeys.import(stored, null) as? SshKeys.Imported.Ok ?: error("could not import stored SSH key")
            key = imported.privateKey
            log.line("WPISNIK-PUBKEY ${imported.publicLine}")
            "loaded and imported stored SSH key"
        }
        DeviceChecks.runShared(log, config, key, work)
        log.check(DeviceChecks.RUN_TOTAL, "no-non-sdk-api") {
            drainListener()
            val violations = nonSdk.get()
            check(violations == 0) { "$violations non-SDK API violations" }
            "no non-SDK API violations"
        }
        return true
    }
}

internal class ConfigRefused(reason: String) : Exception(reason)

internal fun readConfig(onEmulator: Boolean, posts: Int, extra: (String) -> String?): GateConfig {
    val base64 = Base64.getDecoder()
    fun bytes(name: String): ByteArray {
        val value = extra(name) ?: throw ConfigRefused("missing $name")
        return try {
            base64.decode(value)
        } catch (_: IllegalArgumentException) {
            throw ConfigRefused("invalid base64 in $name")
        }
    }
    fun text(name: String): String {
        val decoded = bytes(name)
        return try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(decoded)).toString()
        } catch (_: CharacterCodingException) {
            throw ConfigRefused("invalid UTF-8 in $name")
        }
    }
    val urls = listOf("sshUrl", "httpUrl", "noFilterUrl").associateWith(::text)
    Endpoints.refused(urls.values.toList(), onEmulator)?.let { refused ->
        throw ConfigRefused("refused endpoint in ${urls.entries.first { it.value == refused }.key}")
    }
    for ((name, value) in urls) {
        val uri = URI(value) // Already parsed by Endpoints. Match the transport and core URL rules.
        val valid = if (name == "sshUrl") uri.scheme == "ssh" && uri.rawUserInfo?.contains(':') != true
            else uri.scheme == "https" && uri.rawQuery == null && uri.rawFragment == null
        if (!valid) throw ConfigRefused("refused endpoint in $name")
    }
    if (posts <= 0) throw ConfigRefused("missing or invalid posts")
    val ca = text("caPem")
    val otherCa = text("otherCaPem")
    fun parse(name: String, pem: String) = try {
        Tls.certificate(pem)
    } catch (_: CertificateException) {
        throw ConfigRefused("invalid certificate in $name")
    }
    if (parse("caPem", ca) == parse("otherCaPem", otherCa)) throw ConfigRefused("expected distinct certificates")
    return GateConfig(
        sshUrl = urls.getValue("sshUrl"),
        httpUrl = urls.getValue("httpUrl"),
        noFilterUrl = urls.getValue("noFilterUrl"),
        httpUser = text("httpUser"),
        httpPassword = text("httpPassword"),
        hostFingerprint = text("hostFp"),
        posts = posts,
        passphraseKey = bytes("ppKey"),
        passphraseKeyPublic = text("ppPub"),
        caPem = ca,
        otherCaPem = otherCa,
    )
}
