package pl.rycerz.wpisnik.core.git

import java.security.MessageDigest

/** Only newly uploaded content needs encoding. Keep the original bytes of a copied pointer. */
@ConsistentCopyVisibility
internal data class LfsPointer private constructor(val oid: String, val size: Long) {
    fun bytes(): ByteArray = "$VERSION\noid sha256:$oid\nsize $size\n".encodeToByteArray()

    companion object {
        private const val VERSION = "version https://git-lfs.github.com/spec/v1"
        private const val LEGACY = "version https://hawser.github.com/spec/v1"
        private val key = Regex("[a-z0-9.-]+")
        private val hash = Regex("sha256:[a-f0-9]{64}")

        /** Null means the blob passes through as it is, including the empty file. */
        fun forUpload(content: ByteArray): LfsPointer? {
            if (content.isEmpty() || parse(content) != null) return null
            val oid = MessageDigest.getInstance("SHA-256").digest(content).toHexString()
            return LfsPointer(oid, content.size.toLong())
        }

        fun parse(bytes: ByteArray): LfsPointer? {
            if (bytes.size !in 1..1023) return null
            val text = try {
                bytes.decodeToString(throwOnInvalidSequence = true)
            } catch (_: java.nio.charset.CharacterCodingException) {
                return null
            }
            // Accept the reference client's whitespace variants only when reading.
            val normalized = text.trim().replace("\r\n", "\n")
            if ('\r' in normalized) return null
            val lines = normalized.split('\n').filter { it.isNotEmpty() }
            if (lines.isEmpty()) return null
            if (lines.first() != VERSION && lines.first() != LEGACY) return null
            var previous = ""
            var oid: String? = null
            var size: Long? = null
            for (line in lines.drop(1)) {
                val name = line.substringBefore(' ')
                val value = line.substringAfter(' ', "")
                if (name <= previous || name == "version" || !key.matches(name) ||
                    value.isEmpty() || value.startsWith(' ')) return null
                previous = name
                when (name) {
                    "oid" -> {
                        if (!hash.matches(value)) return null
                        oid = value.substringAfter(':')
                    }
                    "size" -> size = value.toLongOrNull()?.takeIf { it >= 0 && it.toString() == value }
                }
            }
            return LfsPointer(oid ?: return null, size ?: return null)
        }
    }
}
