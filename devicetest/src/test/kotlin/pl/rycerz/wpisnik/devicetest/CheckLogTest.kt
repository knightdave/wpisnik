package pl.rycerz.wpisnik.devicetest

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckLogTest {
    @Test fun linesHaveTheExactFormat() {
        val out = mutableListOf<String>()
        val log = CheckLog { out += it }
        log.check(2, "ok") { "fine" }
        log.check(3, "bad") { throw IllegalStateException("outer", IOException("inner\nline")) }
        log.done()

        val main = out.filterNot { it.startsWith("WPISNIK-TRACE ") }
        assertEquals(listOf(
            "WPISNIK-CHECK 2 PASS ok: fine",
            "WPISNIK-CHECK 3 FAIL bad: java.lang.IllegalStateException: outer <- java.io.IOException: inner line",
            "WPISNIK-DONE 1/2",
        ), main)
        assertEquals(out.indexOf(main[1]) + 1, out.indexOfFirst { it.startsWith("WPISNIK-TRACE 3 ") })
        assertEquals(1, log.passed)
        assertEquals(2, log.total)

        out.clear()
        log.line("WPISNIK-PUBKEY ssh-ed25519 synthetic")
        assertEquals(listOf("WPISNIK-PUBKEY ssh-ed25519 synthetic"), out)
    }

    @Test fun traceUsesTheThrowablesOwnDisplayText() {
        val out = mutableListOf<String>()
        val custom = object : IOException("summary") {
            override fun toString() = "custom display\nline"
        }
        CheckLog(out::add).check(3, "bad") { throw custom }
        assertEquals("WPISNIK-CHECK 3 FAIL bad: ${custom.javaClass.name}: summary", out.first())
        assertEquals("WPISNIK-TRACE 3 custom display line", out[1])
    }

    @Test fun aFailureKeepsItsStackTraceAndCauses() {
        val out = mutableListOf<String>()
        CheckLog { out += it }.check(5, "link") {
            throw NoClassDefFoundError("javax/security/auth/login/FailedLoginException")
        }
        assertEquals("WPISNIK-CHECK 5 FAIL link: java.lang.NoClassDefFoundError: javax/security/auth/login/FailedLoginException", out[0])
        val trace = out.drop(1)
        assertTrue(trace.isNotEmpty() && trace.all { it.startsWith("WPISNIK-TRACE 5 ") && '\n' !in it && '\r' !in it })
        assertTrue(trace.toString(), trace.any { it.contains("at pl.rycerz.wpisnik.devicetest.CheckLogTest") })

        val cause = IOException("inner\r\nline").apply {
            stackTrace = Array(80) { StackTraceElement("Inner", "f$it", "Inner.kt", it + 1) }
        }
        val nested = mutableListOf<String>()
        CheckLog { nested += it }.check(6, "n") {
            throw IllegalStateException("outer " + "x".repeat(2_000), cause).apply {
                stackTrace = Array(80) { StackTraceElement("Outer", "f$it", "Outer.kt", it + 1) }
            }
        }
        assertTrue(nested[0].substringAfter(" FAIL ").length <= 1_500)
        val causeStart = nested.indexOfFirst { it.startsWith("WPISNIK-TRACE 6 Caused by: java.io.IOException: inner") }
        assertTrue(nested.toString(), causeStart in 2..61 && nested.size - causeStart <= 60)
        assertTrue(nested.toString(), nested.drop(causeStart).any { it.contains("at Inner.f0(Inner.kt:1)") })
    }
}
