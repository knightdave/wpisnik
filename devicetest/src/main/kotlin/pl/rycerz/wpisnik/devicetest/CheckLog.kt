package pl.rycerz.wpisnik.devicetest

import java.util.Collections
import java.util.IdentityHashMap

/** Writes check, trace and completion records to the supplied line sink. */
class CheckLog(private val sink: (String) -> Unit) {
    var passed: Int = 0
        private set
    var total: Int = 0
        private set

    fun check(number: Int, name: String, block: () -> String) {
        total++
        val result = try {
            block()
        } catch (failure: Throwable) {
            val causes = failure.gateCauses().joinToString(" <- ") { it.traceHeader() }
            line("WPISNIK-CHECK $number FAIL ${"$name: $causes".singleLine().take(1_500)}")
            writeTrace(number, failure)
            return
        }
        passed++
        line("WPISNIK-CHECK $number PASS $name: $result")
    }

    fun line(text: String) = sink(text.singleLine())

    fun done() = line("WPISNIK-DONE $passed/$total")

    private fun writeTrace(number: Int, failure: Throwable) {
        fun trace(text: String) = line("WPISNIK-TRACE $number $text")
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())

        // Render Java's stack trace format by throwable, so a long outer trace cannot hide a cause.
        fun render(error: Throwable, enclosing: Array<StackTraceElement>, indent: String, caption: String) {
            val header = error.traceHeader()
            if (!seen.add(error)) {
                trace("$indent$caption[CIRCULAR REFERENCE: $header]")
                return
            }
            val frames = error.stackTrace
            var unique = frames.size
            var parent = enclosing.size
            while (unique > 0 && parent > 0 && frames[unique - 1] == enclosing[parent - 1]) {
                unique--
                parent--
            }
            val shared = frames.size - unique
            trace("$indent$caption$header")
            val frameLimit = if (shared > 0) 58 else 59
            for (i in 0 until minOf(unique, frameLimit)) trace("$indent\tat ${frames[i]}")
            if (shared > 0) trace("$indent\t... $shared more")
            error.suppressed.forEach { render(it, frames, "$indent\t", "Suppressed: ") }
            error.cause?.let { render(it, frames, indent, "Caused by: ") }
        }

        render(failure, emptyArray(), "", "")
    }
}

private fun String.singleLine(): String = replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ')

private fun Throwable.traceHeader(): String = message?.let { "${javaClass.name}: $it" } ?: javaClass.name

internal fun Throwable.gateCauses(): Sequence<Throwable> = sequence {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = this@gateCauses
    while (current != null && seen.add(current)) {
        yield(current)
        current = current.cause
    }
}
