package pl.rycerz.wpisnik.devicetest

import android.app.Instrumentation
import android.os.Bundle
import android.os.Process
import android.util.Base64
import android.util.Log

/** Started only on the throwaway signer, for the two HTTPS phases. The UI driver runs separately. */
class FixtureTrust : Instrumentation() {
    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        require(targetContext.packageName == "pl.rycerz.wpisnik")
        val nonce = requireNotNull(arguments.getString("nonce"))
        require(nonce.matches(Regex("[0-9A-Za-z-]{1,64}")))
        val pem = Base64.decode(requireNotNull(arguments.getString("anchor")), Base64.DEFAULT)
        Tls.useOnly(pem.decodeToString())
        Log.i("WpisnikFixture", "Photo TLS pid=${Process.myPid()} nonce=$nonce")
    }
}
