package pl.rycerz.wpisnik.core.git

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime

internal const val LFS_JSON = "application/vnd.git-lfs+json"
internal const val LFS_RESPONSE_LIMIT = 1024 * 1024

internal fun LfsPointer.description() = buildJsonObject {
    put("oid", oid)
    put("size", size)
}

internal fun batchRequest(branch: String, objects: Set<LfsPointer>) = buildJsonObject {
    put("operation", "upload")
    putJsonArray("transfers") { add("basic") }
    putJsonObject("ref") { put("name", "refs/heads/$branch") }
    putJsonArray("objects") { objects.forEach { add(it.description()) } }
}.toString().encodeToByteArray()

internal class LfsAction(val uri: URI, val headers: Map<String, String>, private val expires: Instant?) {
    fun checkTime() {
        if (expires != null && !Instant.now().isBefore(expires)) throw ExpiredGrant()
    }
}

internal class ExpiredGrant : Exception()
internal class LfsObject(val pointer: LfsPointer, val upload: LfsAction, val verify: LfsAction?)

private fun document(bytes: ByteArray): JsonObject {
    validLfs(bytes.size in 1..LFS_RESPONSE_LIMIT)
    val source = bytes.decodeToString(throwOnInvalidSequence = true)
    // Limit nesting before asking the JSON decoder to build a tree, even for ignored fields.
    var depth = 0
    var fields = 0
    var quoted = false
    var escaped = false
    for (c in source) {
        when {
            escaped -> escaped = false
            quoted && c == '\\' -> escaped = true
            c == '"' -> quoted = !quoted
            quoted -> validLfs(c >= ' ')
            c == '{' || c == '[' -> validLfs(++depth <= 16)
            c == '}' || c == ']' -> depth--
            c == ':' -> fields++
        }
    }
    // JsonObject keeps only the last occurrence of a key. Reject any lost fields,
    // including duplicates originally written with different escape sequences.
    val root = Json.parseToJsonElement(source).jsonObject
    fun count(value: JsonElement): Int = when (value) {
        is JsonObject -> value.size + value.values.sumOf { count(it) }
        is JsonArray -> value.sumOf { count(it) }
        else -> 0
    }
    validLfs(fields == count(root))
    return root
}

private fun JsonElement.string(): String {
    validLfs(jsonPrimitive.isString)
    return jsonPrimitive.content
}

private fun JsonElement.number(): Long {
    validLfs(!jsonPrimitive.isString)
    return jsonPrimitive.long.also { validLfs(it.toString() == jsonPrimitive.content) }
}

private val headerName = Regex("(?:authorization|accept|content-type|x-(?:amz|goog|ms|lfs)-[a-z0-9-]+)")

private enum class Action { Discovery, Upload, Verify }

private fun JsonObject.action(started: Instant, kind: Action): LfsAction {
    val discovery = kind == Action.Discovery
    val uri = lfsAddress(getValue("href").string(), discovery)
    val headers = mutableMapOf<String, String>()
    val fields = get("header")?.jsonObject.orEmpty()
    validLfs(fields.size <= 32)
    for ((name, value) in fields) {
        val key = name.lowercase()
        val text = value.string()
        validLfs(name.length <= 128 && key !in headers && text.length in 1..8192 && text.all { it in ' '..'~' })
        // GitLab can suggest chunked uploads. We already know the length and own the framing.
        val chunked = kind == Action.Upload && key == "transfer-encoding" && text == "chunked"
        validLfs(chunked || headerName.matches(key))
        headers[key] = text
    }
    headers.remove("transfer-encoding")
    if (discovery) validLfs(headers.isNotEmpty())
    // The reference client treats Go's zero time and a zero duration as unset.
    val until = get("expires_at")?.let { OffsetDateTime.parse(it.string()).toInstant() }
        ?.takeUnless { it == Instant.parse("0001-01-01T00:00:00Z") }
    val relative = get("expires_in")?.let {
        val seconds = it.number()
        validLfs(seconds in -2147483647L..2147483647L)
        if (seconds == 0L) null else started.plusSeconds(seconds)
    }
    return LfsAction(uri, headers, relative ?: until).also { it.checkTime() }
}

internal fun sshGrant(bytes: ByteArray, started: Instant) = document(bytes).action(started, Action.Discovery)

internal fun batchResponse(bytes: ByteArray, expected: Set<LfsPointer>, started: Instant): List<LfsObject> {
    val response = document(bytes)
    validLfs((response["transfer"]?.string() ?: "basic") == "basic")
    validLfs((response["hash_algo"]?.string() ?: "sha256") == "sha256")
    val rows = response.getValue("objects").jsonArray
    validLfs(rows.size == expected.size)
    val remaining = expected.associateBy { it.oid }.toMutableMap()
    return rows.mapNotNull { item ->
        val row = item.jsonObject
        val pointer = remaining.remove(row.getValue("oid").string()) ?: throw LfsFailure(LfsProblem.Invalid)
        validLfs(row.getValue("size").number() == pointer.size)
        row["error"]?.let {
            val code = it.jsonObject.getValue("code").number()
            validLfs(code in 400..599)
            throw LfsFailure(statusProblem(code.toInt(), batch = false))
        }
        row["authenticated"]?.let { validLfs(!it.jsonPrimitive.isString && it.jsonPrimitive.booleanOrNull != null) }
        val actions = row["actions"]?.jsonObject ?: return@mapNotNull null
        val upload = actions.getValue("upload").jsonObject.action(started, Action.Upload)
        val verify = actions["verify"]?.jsonObject?.action(started, Action.Verify)
        LfsObject(pointer, upload, verify)
    }
}

internal fun statusProblem(code: Int, batch: Boolean) = when (code) {
    401, 403 -> LfsProblem.Access
    404, 410, 501 -> if (batch) LfsProblem.Missing else LfsProblem.Invalid
    408, 429, in 500..599 -> LfsProblem.Retry
    else -> LfsProblem.Invalid
}
