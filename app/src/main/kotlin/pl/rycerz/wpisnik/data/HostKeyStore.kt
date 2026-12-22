package pl.rycerz.wpisnik.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.HostKeyTrust
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** One pinned key per host and port. Share one store per pin file among concurrent callers. */
class HostKeyStore(private val file: File) : HostKeyTrust {
    data class Mismatch(val pinned: HostKeyOffer?, val offered: HostKeyOffer)

    sealed interface Verdict {
        data object Trusted : Verdict
        data object Unknown : Verdict
        // A null pin means the pin file was unreadable, not absent.
        data class Changed(val pinned: HostKeyOffer?) : Verdict
    }

    /** The offer and previous verdict as they were when this store saw the key. */
    data class Challenge(val offered: HostKeyOffer, val previous: Verdict, val observation: Long)

    enum class PinResult { PINNED, STALE, WRITE_FAILED }

    private val changesFile = File(file.parentFile, "host-key-changes.json")
    private val sightings = mutableMapOf<Endpoint, Sighting>()
    private val mismatches = mutableMapOf<Endpoint, Mismatch>()
    private var observation = 0L
    private val _changes = MutableStateFlow(0L)

    /** Invalidate displayed mismatches when a new sighting or pin can change their presentation. */
    internal val changes = _changes.asStateFlow()

    @Synchronized
    fun verdict(offer: HostKeyOffer): Verdict = verdictFor(offer, readRecords<PinDto>(file))

    @Synchronized
    override fun accept(offer: HostKeyOffer): Boolean {
        val verdict = verdict(offer)
        val endpoint = offer.endpoint
        val previous = sightings.put(endpoint, Sighting(offer, verdict, ++observation))
        if (verdict is Verdict.Changed) {
            mismatches[endpoint] = Mismatch(verdict.pinned, offer)
            val changes = readRecords<ChangeDto>(changesFile)
            if (changes != null) {
                val remaining = changes.filterNot { it.offered.endpoint == endpoint }
                writeRecords(changesFile, remaining + ChangeDto(verdict.pinned?.let(::PinDto), PinDto(offer)))
            }
        }
        if (verdict is Verdict.Changed || previous?.verdict is Verdict.Changed) _changes.value++
        return verdict == Verdict.Trusted
    }

    // An already trusted endpoint can still differ from the key saved for one folder.
    // These observations cannot be used to replace a host pin through pin().
    @Synchronized
    internal fun trustedSighting(offer: HostKeyOffer): Challenge? {
        val seen = sightings[offer.endpoint] ?: return null
        if (seen.offer != offer || seen.verdict != Verdict.Trusted || verdict(offer) != Verdict.Trusted) return null
        return Challenge(offer, Verdict.Trusted, seen.observation)
    }

    @Synchronized
    fun challenge(offer: HostKeyOffer): Challenge? {
        val seen = sightings[offer.endpoint] ?: return null
        if (seen.offer != offer || seen.verdict == Verdict.Trusted) return null
        return Challenge(seen.offer, seen.verdict, seen.observation)
    }

    @Synchronized
    fun pin(shown: Challenge): PinResult {
        if (challenge(shown.offered) != shown) return PinResult.STALE
        val pins = readRecords<PinDto>(file)
        if (verdictFor(shown.offered, pins) != shown.previous) return PinResult.STALE

        val endpoint = shown.offered.endpoint
        val updated = pins.orEmpty().filterNot { it.endpoint == endpoint } + PinDto(shown.offered)
        if (!writeRecords(file, updated)) return PinResult.WRITE_FAILED

        sightings.remove(endpoint)
        clearMismatch(endpoint)
        _changes.value++
        return PinResult.PINNED
    }

    @Synchronized
    fun mismatch(host: String, port: Int): Mismatch? {
        val endpoint = Endpoint(host, port)
        val change = mismatches[endpoint] ?: readRecords<ChangeDto>(changesFile)
            ?.lastOrNull { it.offered.endpoint == endpoint }
            ?.let { Mismatch(it.pinned?.toOffer(), it.offered.toOffer()) }
        return change?.takeUnless { verdict(it.offered) == Verdict.Trusted }
    }

    private fun clearMismatch(endpoint: Endpoint) {
        val changes = readRecords<ChangeDto>(changesFile) ?: return
        val remaining = changes.filterNot { it.offered.endpoint == endpoint }
        // If cleanup fails, retain the in-memory record instead of exposing an older disk record.
        // mismatch() ignores the record once its offered key is pinned.
        if (remaining.size == changes.size || writeRecords(changesFile, remaining)) mismatches.remove(endpoint)
    }

    private data class Sighting(val offer: HostKeyOffer, val verdict: Verdict, val observation: Long)
}

private data class Endpoint(val host: String, val port: Int)
private val HostKeyOffer.endpoint get() = Endpoint(host, port)

@Serializable
private data class PinDto(val host: String, val port: Int, val keyType: String, val fingerprint: String) {
    constructor(offer: HostKeyOffer) : this(offer.host, offer.port, offer.keyType, offer.fingerprint)

    val endpoint get() = Endpoint(host, port)
    fun toOffer() = HostKeyOffer(host, port, keyType, fingerprint)
}

@Serializable
private data class ChangeDto(val pinned: PinDto?, val offered: PinDto)

private fun verdictFor(offer: HostKeyOffer, pins: List<PinDto>?): HostKeyStore.Verdict {
    if (pins == null) return HostKeyStore.Verdict.Changed(null)
    val candidate = PinDto(offer)
    val endpointPins = pins.filter { it.endpoint == candidate.endpoint }
    val pinned = endpointPins.firstOrNull() ?: return HostKeyStore.Verdict.Unknown
    // Conflicting records cannot establish which previous key was approved.
    if (endpointPins.any { it != pinned }) return HostKeyStore.Verdict.Changed(null)
    return if (candidate == pinned) HostKeyStore.Verdict.Trusted else HostKeyStore.Verdict.Changed(pinned.toOffer())
}

// A confirmed absence represents no records; an indeterminate or invalid file is not empty.
private inline fun <reified T> readRecords(file: File): List<T>? = try {
    val path = file.toPath()
    when {
        Files.notExists(path, NOFOLLOW_LINKS) -> emptyList()
        Files.isRegularFile(path, NOFOLLOW_LINKS) -> Json.decodeFromString<List<T>>(
            Files.readAllBytes(path).decodeToString(throwOnInvalidSequence = true),
        )
        else -> null
    }
} catch (_: IOException) {
    null
} catch (_: SerializationException) {
    null
} catch (_: SecurityException) {
    null
}

private inline fun <reified T> writeRecords(file: File, records: List<T>): Boolean = try {
    atomicWrite(file, Json.encodeToString(records).encodeToByteArray(throwOnInvalidSequence = true))
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}
