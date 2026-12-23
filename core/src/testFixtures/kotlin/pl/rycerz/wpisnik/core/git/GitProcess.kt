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
import java.util.concurrent.atomic.AtomicBoolean

/** Native git with no inherited git config, identity, agents or prompting. [exec] captures up to 64 MiB of stdout. */
object GitProcess {
    private val home by lazy { Files.createTempDirectory("wpisnik-git-home-") }

    // A receive advertisement can run several synchronous git helpers on one HTTP worker.
    private val requestDeadline = ThreadLocal<Long>()

    internal fun <T> withRequestDeadline(deadline: Long, action: () -> T): T {
        check(requestDeadline.get() == null)
        requestDeadline.set(deadline)
        try {
            return action()
        } finally {
            requestDeadline.remove()
        }
    }

    fun builder(dir: File?, command: List<String>, env: Map<String, String> = emptyMap()): ProcessBuilder {
        val cwd = (dir ?: home.toFile()).canonicalFile
        val ceiling = (cwd.parentFile ?: cwd).path
        require(File.pathSeparatorChar !in ceiling) { "Fixture Git directory cannot be expressed as a Git ceiling" }
        return ProcessBuilder(command).directory(cwd).apply {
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
                // Ceilings only match strict ancestors of cwd. Stop before examining its parent.
                put("GIT_CEILING_DIRECTORIES", ceiling)
            }
        }
    }

    fun exec(
        dir: File?, command: List<String>, stdin: ByteArray = ByteArray(0), env: Map<String, String> = emptyMap(),
    ): ByteArray {
        val requestLimit = requestDeadline.get()
        val deadline = requestLimit ?: (System.nanoTime() + SECONDS.toNanos(60))
        if (deadline - System.nanoTime() <= 0) throw FixtureRequestTimeout()
        return FixtureProcess(builder(dir, command, env), supervised = requestLimit != null).use { owned ->
            val process = owned.process
            val input = fixtureIo { process.outputStream.use { it.write(stdin) } }
            val output = fixtureIo {
                process.inputStream.use {
                    try {
                        it.readBounded(CAPTURE_LIMIT, "subprocess stdout")
                    } catch (e: FixtureSizeLimitException) {
                        owned.cancel()
                        throw e
                    }
                }
            }
            val errors = fixtureIo { process.errorStream.use { it.drainDiagnostic() } }
            try {
                if (!process.waitFor(deadline - System.nanoTime(), NANOSECONDS)) throw TimeoutException()
                val exit = process.exitValue()
                val stdout = try {
                    output.get(deadline - System.nanoTime(), NANOSECONDS)
                } catch (e: ExecutionException) {
                    // A capture overflow may have caused the nonzero exit. Preserve the size error.
                    if (e.cause is FixtureSizeLimitException || exit == 0) throw e
                    null
                }
                val stderr = errors.get(deadline - System.nanoTime(), NANOSECONDS)
                // Avoid putting argument lists (such as URLs with fixture passwords) in errors.
                if (exit != 0) throw IOException("Fixture subprocess exited $exit: $stderr")
                input.get(deadline - System.nanoTime(), NANOSECONDS)
                checkNotNull(stdout)
            } catch (e: TimeoutException) {
                if (requestLimit != null) throw FixtureRequestTimeout()
                throw IOException("Fixture subprocess exceeded 60 seconds", e)
            } catch (e: ExecutionException) {
                val cause = e.cause
                if (cause is FixtureSizeLimitException) throw cause
                throw IOException("Fixture subprocess I/O failed", cause)
            } finally {
                input.cancel(true)
                output.cancel(true)
                errors.cancel(true)
            }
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

internal class FixtureRequestTimeout : IOException("HTTP fixture Git deadline expired")

class FixtureSizeLimitException(source: String, limit: Int) : IOException("Fixture $source exceeded $limit bytes")

internal fun InputStream.readBounded(limit: Int, source: String): ByteArray = readNBytes(limit + 1).also {
    if (it.size > limit) throw FixtureSizeLimitException(source, limit)
}

internal fun InputStream.drainDiagnostic(): String {
    val prefix = readNBytes(DIAGNOSTIC_LIMIT)
    val discarded = transferTo(java.io.OutputStream.nullOutputStream())
    return prefix.decodeToString().trimEnd() + if (discarded > 0) " [truncated]" else ""
}

// The pinned Linux dev shell supplies Python. Java's ProcessHandle.descendants() cannot
// recover children after reparenting. A subreaper per invocation adopts and reaps only
// this Git tree, even if an intermediate parent exits before Java observes the child.
// A test's own Git call runs to its end, so it skips the 50 ms this costs. A server's call can be cut off.
internal class FixtureProcess(builder: ProcessBuilder, supervised: Boolean = true) : AutoCloseable {
    val process: Process = (if (supervised) builder.command(listOf("python3", "-I", "-c", SUPERVISOR) + builder.command()) else builder).start()
    private val cancelled = AtomicBoolean()
    val wasCancelled: Boolean get() = cancelled.get()

    fun cancel() {
        if (process.isAlive && cancelled.compareAndSet(false, true)) {
            // Signal the supervisor without closing Java's pipes or killing the reaper.
            process.toHandle().destroy()
        }
    }

    override fun close() {
        cancel()
        awaitFixtureCleanup("subprocess tree") { process.waitFor(it, NANOSECONDS) }
    }
}

internal fun awaitFixtureCleanup(what: String, await: (Long) -> Boolean) {
    val deadline = System.nanoTime() + SECONDS.toNanos(5)
    var interrupted = false
    try {
        while (true) {
            val remaining = (deadline - System.nanoTime()).coerceAtLeast(0)
            try {
                check(await(remaining)) { "Fixture $what did not terminate within five seconds" }
                return
            } catch (_: InterruptedException) {
                interrupted = true
                check(remaining > 0) { "Fixture $what did not terminate within five seconds" }
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

private val SUPERVISOR = """
    import ctypes, os, signal, subprocess, sys, time

    stopping = False
    def stop(signum, frame):
        global stopping
        stopping = True

    signal.signal(signal.SIGTERM, stop)
    libc = ctypes.CDLL(None, use_errno=True)
    if libc.prctl(36, 1, 0, 0, 0):  # PR_SET_CHILD_SUBREAPER
        errno = ctypes.get_errno()
        raise OSError(errno, os.strerror(errno))
    if stopping:
        sys.exit(143)
    child = subprocess.Popen(sys.argv[1:])
    os.close(0)
    os.close(1)
    status = None
    while True:
        try:
            pid, code = os.waitpid(-1, os.WNOHANG)
        except ChildProcessError:
            break
        if status is None and pid == child.pid:
            status = os.waitstatus_to_exitcode(code)
        if stopping or status is not None:
            # Kill direct children only, then repeat as their children are adopted.
            # No PID here can be reused before this process reaps it in waitpid.
            # Repeat the /proc read because concurrent exits can hide a sibling.
            with open('/proc/thread-self/children') as children:
                for owned in children.read().split():
                    try:
                        os.kill(int(owned), signal.SIGKILL)
                    except ProcessLookupError:
                        pass
        if not pid:
            time.sleep(0.01)
    child.returncode = status
    sys.exit(128 - status if status < 0 else status)
""".trimIndent()

internal const val FIXTURE_REPO_NAME = "[A-Za-z0-9][A-Za-z0-9._-]*"
private val fixtureRepoNamePattern = Regex(FIXTURE_REPO_NAME)

internal fun fixtureRepoName(name: String): String {
    require(fixtureRepoNamePattern.matches(name) && ".." !in name) { "Invalid fixture repository name" }
    return name
}
