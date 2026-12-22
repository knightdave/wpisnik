package pl.rycerz.wpisnik.gateprobe

import android.app.Instrumentation
import android.os.Bundle
import android.os.Process
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** Started only on the throwaway signer, for the two HTTPS phases. The UI driver runs separately. */
class FixtureTrust : Instrumentation() {
    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        require(targetContext.packageName == "pl.rycerz.wpisnik")
        val nonce = requireNotNull(arguments.getString("nonce"))
        require(nonce.matches(Regex("[0-9A-Za-z-]{1,64}")))
        val pem = Base64.decode(requireNotNull(arguments.getString("anchor")), Base64.DEFAULT)
        // Keep this APK free of the client libraries being exercised in the app.
        val cert = CertificateFactory.getInstance("X.509").generateCertificates(pem.inputStream()).single()
        val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("fixture", cert)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
        val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
        Log.i("WpisnikFixture", "Photo TLS pid=${Process.myPid()} nonce=$nonce")
    }
}
