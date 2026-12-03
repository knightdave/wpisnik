package pl.rycerz.wpisnik.gateprobe

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.util.Log

private const val TAG = "WpisnikProbe"
private val validNonce = Regex("[0-9A-Za-z-]{1,64}")

class ProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val nonce = intent.getStringExtra("nonce")?.takeIf(validNonce::matches) ?: "invalid"
        Log.i(TAG, "WPISNIK-PROBE start pid=${Process.myPid()} uid=${Process.myUid()} nonce=$nonce")
        try {
            // Correlation only: even if protection regresses, this intent requests no phase.
            startActivity(Intent()
                .setClassName("pl.rycerz.wpisnik.devicetest", "pl.rycerz.wpisnik.devicetest.CheckActivity")
                .putExtra("nonce", nonce)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Log.i(TAG, "WPISNIK-PROBE started")
        } catch (denied: SecurityException) {
            Log.i(TAG, "WPISNIK-PROBE denied ${denied.message.orEmpty().singleLine()}")
        } catch (failure: Throwable) {
            Log.i(TAG, "WPISNIK-PROBE error ${failure.javaClass.name}: ${failure.message.orEmpty().singleLine()}")
        } finally {
            finish()
        }
    }
}

private fun String.singleLine() = replace('\n', ' ').replace('\r', ' ')
