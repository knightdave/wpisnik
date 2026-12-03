package pl.rycerz.wpisnik.core.git

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException

/** Native git with no inherited git config, identity, agents or prompting. */
object GitProcess {
    private val home by lazy { Files.createTempDirectory("wpisnik-git-home-") }

    fun builder(dir: File?, command: List<String>, env: Map<String, String> = emptyMap()): ProcessBuilder =
        ProcessBuilder(command).directory(dir).apply {
            environment().apply {
                clear()
                put("PATH", System.getenv("PATH").orEmpty())
                put("HOME", home.toString())
                put("LC_ALL", "C")
                put("TZ", "UTC")
                put("GIT_CONFIG_NOSYSTEM", "1")
                put("GIT_CONFIG_GLOBAL", "/dev/null")
                put("GIT_TERMINAL_PROMPT", "0")
                for (person in listOf("AUTHOR", "COMMITTER")) {
                    put("GIT_${person}_NAME", "Fixture")
                    put("GIT_${person}_EMAIL", "fixture@example.invalid")
                    put("GIT_${person}_DATE", "2026-01-01T12:00:00Z")
                }
                // The HTTP fixture advertises Negotiate first; use Basic directly with git >= 2.46.
                put("GIT_CONFIG_COUNT", "1")
                put("GIT_CONFIG_KEY_0", "http.proactiveAuth")
                put("GIT_CONFIG_VALUE_0", "basic")
                putAll(env)
            }
        }

    fun exec(
        dir: File?, command: List<String>, stdin: ByteArray = ByteArray(0), env: Map<String, String> = emptyMap(),
    ): ByteArray {
        val process = builder(dir, command, env).start()
        val deadline = System.nanoTime() + SECONDS.toNanos(60)
        val input = fixtureIo { process.outputStream.use { it.write(stdin) } }
        val output = fixtureIo { process.inputStream.use { it.readBounded(CAPTURE_LIMIT) } }
        val errors = fixtureIo { process.errorStream.use { it.drainDiagnostic() } }
        try {
            if (!process.waitFor(deadline - System.nanoTime(), NANOSECONDS)) throw TimeoutException()
            val exit = process.exitValue()
            val stderr = errors.get(deadline - System.nanoTime(), NANOSECONDS)
            // Avoid putting argument lists (such as URLs with fixture passwords) in errors.
            if (exit != 0) throw IOException("Fixture subprocess exited $exit: $stderr")
            input.get(deadline - System.nanoTime(), NANOSECONDS)
            return output.get(deadline - System.nanoTime(), NANOSECONDS)
        } catch (e: TimeoutException) {
            stopFixtureProcess(process, force = true)
            throw IOException("Fixture subprocess exceeded 60 seconds", e)
        } catch (e: ExecutionException) {
            throw IOException("Fixture subprocess I/O failed", e.cause)
        } finally {
            input.cancel(true)
            output.cancel(true)
            errors.cancel(true)
            stopFixtureProcess(process)
        }
    }

    fun run(
        dir: File?, vararg args: String, stdin: ByteArray = ByteArray(0), env: Map<String, String> = emptyMap(),
    ): ByteArray = exec(dir, listOf("git", *args), stdin, env)

    fun text(dir: File?, vararg args: String, env: Map<String, String> = emptyMap()): String =
        run(dir, *args, env = env).decodeToString().trim()
}

private const val CAPTURE_LIMIT = 64 * 1024 * 1024
private const val DIAGNOSTIC_LIMIT = 64 * 1024

// On JDK 21, blocking on process pipes can pin a virtual thread's carrier.
internal fun <T> fixtureIo(block: () -> T): FutureTask<T> =
    FutureTask(Callable { block() }).also { Thread.ofPlatform().daemon().name("fixture-io").start(it) }

internal fun InputStream.readBounded(limit: Int): ByteArray = readNBytes(limit + 1).also {
    if (it.size > limit) throw IOException("Fixture stream exceeded $limit bytes")
}

internal fun InputStream.drainDiagnostic(): String {
    val prefix = readNBytes(DIAGNOSTIC_LIMIT)
    val discarded = transferTo(java.io.OutputStream.nullOutputStream())
    return prefix.decodeToString().trimEnd() + if (discarded > 0) " [truncated]" else ""
}

internal fun stopFixtureProcess(process: Process, force: Boolean = false) {
    if (!process.isAlive) return
    val root = process.toHandle()
    val processes = root.descendants().use { listOf(root) + it.toList() }
    val deadline = System.nanoTime() + SECONDS.toNanos(5)
    try {
        if (!force) {
            processes.forEach { it.destroy() }
            for (handle in processes) {
                if (handle.isAlive) handle.onExit().get(deadline - System.nanoTime(), NANOSECONDS)
            }
        }
    } catch (_: TimeoutException) {
        // Force any remaining process below.
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    } finally {
        processes.filter { it.isAlive }.forEach { it.destroyForcibly() }
    }
}

internal const val FIXTURE_REPO_NAME = "[A-Za-z0-9][A-Za-z0-9._-]*"
private val fixtureRepoNamePattern = Regex(FIXTURE_REPO_NAME)

internal fun fixtureRepoName(name: String): String {
    require(fixtureRepoNamePattern.matches(name) && ".." !in name) { "Invalid fixture repository name" }
    return name
}
