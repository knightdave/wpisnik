package pl.rycerz.wpisnik.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.data.localHost

/** One pending action in this navigation entry. Do not persist a connection across process death. */
internal class LocalAccess(private val missing: () -> Boolean) {
    enum class Step { Explain, Requesting, Denied, Settings }

    var step by mutableStateOf<Step?>(null)
        private set
    val denied get() = step == Step.Denied
    private var resume: (() -> Unit)? = null

    fun before(address: RemoteAddress?, granted: () -> Unit): Boolean {
        if (step != null) return true
        if (address == null || !localHost(address.host) || !missing()) return false
        offer(granted)
        return true
    }

    fun offer(granted: () -> Unit) {
        if (step != null) return
        resume = granted
        step = Step.Explain
    }

    fun dismiss() {
        resume = null
        // Keep the result slot occupied until the original launcher responds.
        if (step == Step.Explain || step == Step.Denied) step = null
    }

    fun launch(): Boolean {
        val next = when (step) {
            Step.Explain -> Step.Requesting
            Step.Denied -> Step.Settings
            else -> return false
        }
        step = next
        if (missing()) return true
        returned()
        return false
    }

    fun returned() {
        val from = step
        if (from != Step.Requesting && from != Step.Settings) return
        val action = resume
        if (action != null && missing()) {
            step = Step.Denied
            return
        }
        resume = null
        step = null
        action?.invoke()
    }
}
