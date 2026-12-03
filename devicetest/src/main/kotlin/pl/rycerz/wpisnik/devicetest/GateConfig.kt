package pl.rycerz.wpisnik.devicetest

data class GateConfig(
    val sshUrl: String,
    val httpUrl: String,
    val noFilterUrl: String,
    val httpUser: String,
    val httpPassword: String,
    val hostFingerprint: String,
    val posts: Int,
    val passphraseKey: ByteArray,      // OpenSSH ed25519 key encrypted with "right horse".
    val passphraseKeyPublic: String,   // Authorized public key without its comment.
    val caPem: String? = null,         // Run CA; null for the plain HTTP JVM fixture.
    val otherCaPem: String? = null,    // Unrelated CA for check 5's negative control.
) {
    override fun toString(): String = "GateConfig(<redacted>)"
}
