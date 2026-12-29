package pl.rycerz.wpisnik.outbox

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.jsonPrimitive
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.PreparedCommit
import pl.rycerz.wpisnik.core.git.REGULAR_FILE
import pl.rycerz.wpisnik.core.git.TreeEntry
import java.math.BigInteger
import java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME
import pl.rycerz.wpisnik.core.git.isObjectId

/**
 * The queue already stores the ordered paths, raw blobs, date, message and removal candidates.
 * Keep just the remaining inputs here. A clear bit means this commit reused the file.
 */
@Serializable
internal data class PreparedAttempt(
    val parent: String,
    val commit: String,
    val name: String,
    val email: String,
    val blobs: List<String>,
    @Serializable(FileBits::class) val written: BigInteger,
    val checksum: String,
) {
    val author: Identity get() = Identity(name, email)

    fun matches(mark: Attempt, destination: Destination, date: String, message: String, files: List<FileRecord>,
        change: PostChange?): Boolean {
        if (!isObjectId(parent) || !isObjectId(commit) || blobs.size != files.size ||
            written.signum() < 0 || written.bitLength() > files.size || !blobs.all(::isObjectId)) return false
        if (files.isNotEmpty() && (blobs[0] != mark.blob || !written.testBit(0))) return false
        return checksum == digest(mark, destination, date, message, files, change)
    }

    fun digest(mark: Attempt, destination: Destination, date: String, message: String,
        files: List<FileRecord>, change: PostChange?): String = digest {
        fun field(text: String) = field(text.encodeToByteArray())
        field("push-v4")
        field(destination.address)
        field(destination.branch)
        field(mark.base)
        field(mark.path)
        field(mark.blob)
        field(mark.manifest.orEmpty())
        field(parent)
        field(commit)
        field(name)
        field(email)
        field(date)
        field(message)
        field(written.toString())
        field(files.size.toString())
        files.forEachIndexed { index, file ->
            field(file.path)
            field(file.blob)
            field(file.mode(change).toString())
            field(blobs[index])
        }
    }
}

/** One bit per file, in the plain JSON number that held an Int when a post had at most ten photos. */
@OptIn(ExperimentalSerializationApi::class)
private object FileBits : KSerializer<BigInteger> {
    override val descriptor = PrimitiveSerialDescriptor("FileBits", PrimitiveKind.LONG)
    override fun serialize(encoder: Encoder, value: BigInteger) =
        (encoder as JsonEncoder).encodeJsonElement(JsonUnquotedLiteral(value.toString()))
    override fun deserialize(decoder: Decoder): BigInteger =
        (decoder as JsonDecoder).decodeJsonElement().jsonPrimitive.content.toBigInteger()
}

private fun FileRecord.mode(change: PostChange?): Int =
    if (photo == null && change != null && !change.asNew) change.expected.mode else REGULAR_FILE

internal fun Claim.bind(mark: Attempt, outputs: List<String>, prepared: PreparedCommit): Attempt {
    check(prepared.message == message && prepared.time == sentAt && outputs.size == files.size)
    val written = prepared.writes.associateBy { it.path }
    var mask = BigInteger.ZERO
    for ((index, file) in files.withIndex()) {
        val entry = written[file.path] ?: continue
        check(entry == TreeEntry(file.path, outputs[index], file.mode(change)))
        mask = mask.setBit(index)
    }
    check(mask.bitCount() == prepared.writes.size)
    val deleted = buildList {
        if (change?.delete == true) add(path)
        for (index in mark.removals) add(requireNotNull(change).removals[index].path)
    }
    check(deleted == prepared.deletes)
    val receipt = PreparedAttempt(prepared.parent, prepared.id, prepared.author.name, prepared.author.email,
        outputs, mask, "")
    val bound = mark.copy(manifest = "v4:" + mark.manifest.orEmpty())
    val checksum = receipt.digest(bound, destination, ISO_OFFSET_DATE_TIME.format(sentAt), message, files, change)
    return bound.copy(prepared = receipt.copy(checksum = checksum))
}
