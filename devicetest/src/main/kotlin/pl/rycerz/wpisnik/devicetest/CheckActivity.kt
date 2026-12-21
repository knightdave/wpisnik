package pl.rycerz.wpisnik.devicetest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.StrictMode
import android.util.Log
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.net.URI
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import pl.rycerz.wpisnik.core.git.SshKeys
import pl.rycerz.wpisnik.devicetest.GateLifecycle.Admission

private const val TAG = "WpisnikCheck"
private const val LAUNCH_TAG = "WpisnikLaunch"
private const val OWNER_STATE = "gateOwnerId"
private const val WARM_REFUSED_STATE = "gateWarmRefused"
private val logToken = Regex("[0-9A-Za-z-]{1,64}")

class CheckActivity : Activity() {
    private lateinit var output: TextView
    private lateinit var notice: TextView
    private var ownsView = false
    private var warmRefused = false
    private val render: (String) -> Unit = { output.text = it }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val admission = GateProcess.lifecycle.onCreate(
            restoring = savedInstanceState != null,
            savedOwnerId = savedInstanceState?.getString(OWNER_STATE),
        )
        ownsView = admission == Admission.START || admission == Admission.REATTACH
        output = TextView(this)
        notice = TextView(this).apply { visibility = View.GONE }
        val scroll = ScrollView(this).apply { addView(output) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(notice)
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })
        when (admission) {
            Admission.START -> GateProcess.start(applicationContext, intent)
            Admission.REATTACH -> if (savedInstanceState?.getBoolean(WARM_REFUSED_STATE) == true) {
                showRefusal(Admission.REFUSE_WARM, report = false)
            }
            else -> showRefusal(admission)
        }
    }

    override fun onStart() {
        super.onStart()
        if (ownsView) GateProcess.lifecycle.attach(render)
    }

    override fun onStop() {
        if (ownsView) GateProcess.lifecycle.detach(render)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (ownsView) outState.putString(OWNER_STATE, GateProcess.lifecycle.ownerId)
        outState.putBoolean(WARM_REFUSED_STATE, warmRefused)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        showRefusal(GateProcess.lifecycle.onNewIntent())
    }

    private fun showRefusal(admission: Admission, report: Boolean = true) {
        warmRefused = admission == Admission.REFUSE_WARM
        val message = if (warmRefused) "Warm launch refused; force-stop before starting a phase."
            else "Restoration refused; no matching phase in this process. Force-stop before starting a phase."
        // These are not new phases; never emit START, DONE, or other check records for them.
        if (report) Log.w(LAUNCH_TAG, message)
        notice.text = if (ownsView) "$message\nOutput below is from the original launch." else message
        notice.visibility = View.VISIBLE
    }
}

private object GateProcess {
    private val main = Handler(Looper.getMainLooper())
    val lifecycle = GateLifecycle(
        ownerId = UUID.randomUUID().toString(),
        postRefresh = { refresh -> main.postDelayed({ refresh() }, 16) },
        emit = { Log.i(TAG, it) },
    )

    fun start(context: Context, intent: Intent) {
        val launch = Intent(intent)
        thread(name = "wpisnik-check") { GateWorker(context).run(launch) }
    }
}

internal class GateVmListener(
    private val log: CheckLog,
    private val restorePolicy: () -> Unit,
) : AutoCloseable, Executor {
    private val executor = Executors.newSingleThreadExecutor()
    private val callbackFailure = AtomicReference<Throwable?>()
    @Volatile private var drainAborted = false
    val nonSdk = AtomicInteger()

    override fun execute(callback: Runnable) {
        synchronized(executor) {
            // A StrictMode call already in flight can hold the old executor after restore.
            if (!executor.isShutdown) {
                executor.execute { runCallback(callback) }
                return
            }
            nonSdk.incrementAndGet()
        }
        // The framework still reported a violation. Preserve the evidence without running
        // its policy-changing wrapper after the phase has restored the baseline.
        log.line("WPISNIK-NONSDK notification delivered after listener shutdown")
    }

    private fun runCallback(callback: Runnable) {
        try {
            callback.run()
        } catch (failure: Throwable) {
            // Report via the phase worker so DONE cannot race a listener crash.
            callbackFailure.compareAndSet(null, failure)
        } finally {
            // A callback that survives a timed-out or interrupted close can still
            // write the framework's saved policy when its runnable finally exits.
            if (drainAborted) restorePolicy()
        }
    }

    fun install() {
        StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder()
            .detectNonSdkApiUsage()
            .penaltyListener(this) { violation ->
                nonSdk.incrementAndGet()
                log.line("WPISNIK-NONSDK ${violation.message.orEmpty()}")
            }
            .build())
    }

    // Only the worker closes: once before check 17, or via use on any other exit path.
    override fun close() {
        if (executor.isShutdown) return
        try {
            try {
                restorePolicy()
            } finally {
                synchronized(executor) { executor.shutdown() }
            }
            // All admitted callbacks finish before check 17 or DONE. Neither the ingress
            // lock nor the transcript lock is held while waiting for the listener thread.
            check(executor.awaitTermination(10, SECONDS)) { "StrictMode listener did not drain" }
            callbackFailure.get()?.let { throw it }
        } finally {
            if (!executor.isTerminated) {
                drainAborted = true
                executor.shutdownNow()
            }
            // The framework's runnable restores the policy it captured on entry.
            // Reinstall the baseline after the drain, including after a callback failure.
            restorePolicy()
        }
    }
}

private class GateWorker(private val context: Context) {
    private val filesDir get() = context.filesDir
    fun run(launch: Intent) {
        val phase = launch.getStringExtra("phase")?.let { it.takeIf(logToken::matches) ?: "invalid" } ?: "missing"
        val nonce = launch.getStringExtra("nonce")?.takeIf(logToken::matches) ?: "invalid"
        val log = CheckLog(GateProcess.lifecycle::line)
        log.line("WPISNIK-START $phase pid=${Process.myPid()} nonce=$nonce")
        System.setProperty("user.home", File(filesDir, "home").apply { mkdirs() }.path)
        val previousPolicy = StrictMode.getVmPolicy()
        val completed = GateVmListener(log) { StrictMode.setVmPolicy(previousPolicy) }.use { listener ->
            listener.install()
            when (phase) {
                "keygen" -> {
                    keygen(log)
                    true
                }
                "run" -> runGate(nonce, launch.getStringExtra("digest"), log, listener.nonSdk, listener::close)
                else -> {
                    log.line("WPISNIK-CHECK 0 FAIL phase: unknown phase $phase")
                    false
                }
            }
        }
        // Only expected outcomes reach here, after the listener has stopped. Unexpected
        // failures escape with their crash diagnostics, not a possibly successful DONE.
        if (completed) log.done() else log.line("WPISNIK-DONE 0/1")
    }

    private fun keygen(log: CheckLog) {
        log.check(1, "keygen") {
            check(context.getExternalFilesDir(null)?.isDirectory == true)
            val key = SshKeys.generateEd25519("wpisnik-devicetest")
            check(KeyVault(File(filesDir, "ssh-key.enc")).store(key.privateKey)) { "could not store SSH key" }
            log.line("WPISNIK-PUBKEY ${key.publicLine}")
            "stored encrypted SSH key"
        }
    }

    private fun runGate(nonce: String, digest: String?, log: CheckLog, nonSdk: AtomicInteger, drainListener: () -> Unit): Boolean {
        val config = try {
            val folder = context.getExternalFilesDir(null) ?: throw ConfigRefused("missing input directory")
            readTransfer(File(folder, nonce), digest, Build.HARDWARE in setOf("ranchu", "goldfish"))
                .also { installRunCa(checkNotNull(it.caPem)) }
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
        drainListener()
        log.check(DeviceChecks.RUN_TOTAL, "no-non-sdk-api") {
            val violations = nonSdk.get()
            check(violations == 0) { "$violations non-SDK API violations" }
            "no non-SDK API violations"
        }
        return true
    }
}

internal class ConfigRefused(reason: String) : Exception(reason)

internal fun installRunCa(caPem: String, install: (String) -> Unit = Tls::useOnly) {
    try {
        install(caPem)
    } catch (_: GeneralSecurityException) {
        throw ConfigRefused("could not initialize TLS with caPem")
    } catch (_: IOException) {
        throw ConfigRefused("could not initialize TLS with caPem")
    }
}

// Only the test package receives this file. Never put credentials into an activity intent.
internal fun readTransfer(file: File, digest: String?, onEmulator: Boolean): GateConfig {
    val bytes = try {
        file.inputStream().use { it.readNBytes(65537) }
    } catch (_: IOException) {
        throw ConfigRefused("missing input")
    } finally {
        if (file.exists() && !file.delete()) throw ConfigRefused("cannot remove input")
    }
    try {
        if (bytes.size > 65536 || MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) } != digest) throw ConfigRefused("invalid input")
        val names = listOf("sshUrl", "httpUrl", "noFilterUrl", "httpUser", "httpPassword", "hostFp",
            "posts", "caPem", "otherCaPem", "ppKey", "ppPub")
        val lines = bytes.decodeToString().removeSuffix("\n").split('\n')
        if (lines.size != names.size) throw ConfigRefused("incomplete input")
        val fields = names.zip(lines).toMap()
        return readConfig(onEmulator, fields.getValue("posts").toIntOrNull() ?: 0, fields::get)
    } finally {
        bytes.fill(0)
    }
}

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
    if (parse("caPem", ca) == parse("otherCaPem", otherCa)) {
        throw ConfigRefused("expected distinct certificates in caPem and otherCaPem")
    }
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
