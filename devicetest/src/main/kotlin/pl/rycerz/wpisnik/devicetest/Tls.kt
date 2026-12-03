package pl.rycerz.wpisnik.devicetest

import java.security.KeyStore
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** Installs a single trust anchor for the gate process without changing hostname verification. */
object Tls {
    internal fun certificate(caPem: String): Certificate = caPem.byteInputStream(Charsets.US_ASCII).use {
        CertificateFactory.getInstance("X.509").generateCertificates(it).singleOrNull()
            ?: throw CertificateException("expected one certificate")
    }

    fun useOnly(caPem: String) {
        val certificate = certificate(caPem)
        val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("gate-ca", certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(anchors)
        }
        val context = SSLContext.getInstance("TLS").apply {
            init(null, trust.trustManagers, null)
        }
        HttpsURLConnection.setDefaultSSLSocketFactory(context.socketFactory)
    }
}
