package pl.rycerz.wpisnik.core.post

import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.DateTimeException
import java.time.LocalDate

/** A read-only view over the original Markdown header, including both delimiter lines. */
class FrontMatter private constructor(
    val format: Format,
    val text: String,
    private val fields: Map<String, Field>,
) {
    enum class Format { YAML, TOML }
    data class Parsed(val frontMatter: FrontMatter, val body: String)

    val keys: List<String> get() = fields.keys.toList()
    fun scalar(key: String): String? = (fields[key]?.value as? Scalar)?.text
    fun list(key: String): List<String>? = (fields[key]?.value as? Items)?.elements?.map { it.text }
    fun style(key: String): String? = fields[key]?.value?.style
    internal fun spanText(key: String): String? = fields[key]?.let { text.substring(it.start, it.end) }

    fun with(key: String, value: String): FrontMatter = TODO("Task 8")
    fun withList(key: String, values: List<String>): FrontMatter = TODO("Task 8")
    fun without(key: String): FrontMatter = TODO("Task 8")

    companion object {
        fun decode(bytes: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }

        fun parse(file: String): Parsed? {
            val opening = if (file.startsWith('\uFEFF')) 1 else 0
            val format = when {
                file.startsWith("---", opening) -> Format.YAML
                file.startsWith("+++", opening) -> Format.TOML
                else -> return null
            }
            val delimiter = file.substring(opening, opening + 3)
            val eol = when {
                file.startsWith("\r\n", opening + 3) -> "\r\n"
                file.startsWith("\n", opening + 3) -> "\n"
                else -> return null
            }
            var start = opening + 3 + eol.length
            val lines = mutableListOf<Line>()
            while (start < file.length) {
                val lf = file.indexOf('\n', start)
                val end = if (lf < 0) file.length else lf + 1
                val hasCR = lf > start && file[lf - 1] == '\r'
                if (lf >= 0 && hasCR != (eol == "\r\n")) return null
                val contentEnd = if (lf < 0) end else if (hasCR) lf - 1 else lf
                val line = file.substring(start, contentEnd)
                if (line == delimiter) {
                    val fields = try {
                        HeaderReader(lines, start, format).read()
                    } catch (_: InvalidHeader) {
                        return null
                    }
                    return Parsed(FrontMatter(format, file.substring(0, end), fields), file.substring(end))
                }
                if (!validLine(line, format)) return null
                lines += Line(start, end, line)
                start = end
            }
            return null
        }
    }
}

private typealias Format = FrontMatter.Format

// An invalid declaration anywhere invalidates the block as a whole.
private object InvalidHeader : RuntimeException(null, null, false, false)
private fun invalid(): Nothing = throw InvalidHeader

private sealed interface Value { val style: String? }
private data class Scalar(val text: String, override val style: String) : Value
private data class Items(val elements: List<Scalar>, val form: String) : Value {
    override val style: String get() = "$form " + (elements.firstOrNull()?.style ?: "plain")
}
private object Opaque : Value { override val style: String? = null }
private data class Field(val start: Int, val end: Int, val value: Value)
private data class Line(val start: Int, val end: Int, val text: String) {
    val indent: Int = text.indexOfFirst { it != ' ' }.let { if (it < 0) text.length else it }
}

private fun validLine(text: String, format: Format): Boolean {
    var i = 0
    while (i < text.length) {
        val c = text[i++]
        if (c.isHighSurrogate()) {
            if (i == text.length || !text[i++].isLowSurrogate()) return false
        } else if (c.isLowSurrogate() || c < ' ' && c != '\t' || c == '\u007f') {
            return false
        } else if (format == Format.YAML &&
            (c in '\u0080'..'\u009f' || c == '\u2028' || c == '\u2029' || c == '\ufffe' || c == '\uffff')
        ) {
            return false
        }
    }
    return format != Format.YAML || text.trimStart(' ').firstOrNull() != '\t'
}

private val yamlKey = Regex("[A-Za-z_][A-Za-z0-9_-]*")
private val tomlKey = Regex("[A-Za-z0-9_-]+")
private val tableHeader = Regex("""\[([A-Za-z0-9_-]+)][ \t]*(?:#[^\r\n]*)?""")

private class HeaderReader(
    private val lines: List<Line>,
    private val closingStart: Int,
    private val format: Format,
) {
    private val fields = linkedMapOf<String, Field>()
    private val anchors = mutableSetOf<String>()
    private var next = 0

    private fun cursorFor(text: String) = Cursor(text, format, anchors)

    fun read(): Map<String, Field> {
        if (format == Format.YAML) readYaml() else readToml()
        return fields
    }

    private fun add(key: String, field: Field) {
        if (fields.put(key, field) != null) invalid()
    }

    private fun finishField(key: String, end: Int) {
        fields[key] = fields.getValue(key).copy(end = end)
    }

    // Nested YAML mappings are checked structurally but only root fields are exposed.
    private class Mapping(val indent: Int, val rootKey: String?) {
        val keys = mutableSetOf<String>()
    }

    private fun readYaml() {
        val levels = ArrayDeque<Mapping>()
        levels.addLast(Mapping(0, null))
        var fieldEnd = 0
        fun closeMapping() {
            levels.removeLast().rootKey?.let { finishField(it, fieldEnd) }
        }
        while (next < lines.size) {
            val line = lines[next++]
            if (line.text.isEmpty()) continue
            while (line.indent < levels.last().indent) closeMapping()
            if (line.text.startsWith('#')) continue
            val level = levels.last()
            if (line.indent != level.indent) invalid()
            if (line.text.getOrNull(line.indent) == '#') {
                fieldEnd = line.end
                continue
            }
            val colon = line.text.indexOf(':', line.indent)
            if (colon < 0) invalid()
            val key = line.text.substring(line.indent, colon)
            if (!isYamlStringKey(key) || !level.keys.add(key)) invalid()
            val rest = line.text.substring(colon + 1)
            if (rest.isNotEmpty() && !rest.first().horizontal()) invalid()
            val cursor = cursorFor(rest)
            val value = when {
                cursor.atCommentOrEnd() -> {
                    var child = next
                    var endOfComments = next
                    while (child < lines.size) {
                        val continuation = lines[child]
                        if (continuation.isCommentInside(line.indent)) endOfComments = child + 1
                        else if (continuation.text.isNotEmpty()) break
                        child++
                    }
                    val first = lines.getOrNull(child)
                    when {
                        first != null && first.indent >= line.indent && first.isListItem() &&
                            (first.indent > line.indent || child == next) -> {
                            next = child
                            blockList(first.indent, line.indent)
                        }
                        first != null && first.indent > line.indent -> {
                            next = child
                            levels.addLast(Mapping(first.indent, if (level.indent == 0) key else null))
                            Opaque
                        }
                        else -> {
                            next = endOfComments
                            Opaque
                        }
                    }
                }
                cursor.current == '>' || cursor.current == '|' -> blockScalar(cursor, line.indent)
                else -> value(cursor, line.indent)
            }
            fieldEnd = lines[next - 1].end
            if (level.indent == 0) add(key, Field(line.start, fieldEnd, value))
        }
        while (levels.size > 1) closeMapping()
    }

    private fun Line.isListItem(): Boolean =
        text.startsWith("- ", indent) || text.substring(indent) == "-"

    private fun Line.isCommentInside(parentIndent: Int): Boolean =
        indent > parentIndent && text.getOrNull(indent) == '#'

    private fun blockList(indent: Int, parentIndent: Int): Value {
        val items = mutableListOf<Scalar>()
        var opaque = false
        while (next < lines.size) {
            var first = next
            if (indent > 0) while (first < lines.size && lines[first].text.isEmpty()) first++
            val line = lines.getOrNull(first) ?: break
            if (indent > parentIndent && line.isCommentInside(parentIndent)) {
                next = first + 1
                continue
            }
            if (line.indent != indent || !line.isListItem()) break
            next = first + 1
            val cursor = cursorFor(line.text.substring(indent + 1))
            val item = if (cursor.atCommentOrEnd()) Opaque else value(cursor, indent)
            if (item is Scalar) items += item else opaque = true
        }
        return if (opaque) Opaque else Items(items, "block")
    }

    private fun blockScalar(cursor: Cursor, keyIndent: Int): Scalar {
        val folded = cursor.take() == '>'
        val strip = cursor.accept('-')
        cursor.requireEnd()
        var after = next
        while (after < lines.size && (lines[after].text.isEmpty() || lines[after].indent > keyIndent)) after++
        while (after > next && lines[after - 1].text.isEmpty()) after--
        val body = lines.subList(next, after)
        next = after
        val indent = body.firstOrNull { it.indent < it.text.length }?.indent
        val result = StringBuilder()
        var previousHasText = false
        for ((i, line) in body.withIndex()) {
            val part = when {
                line.indent == line.text.length && (indent == null || line.indent <= indent) -> ""
                line.indent == indent -> line.text.substring(line.indent)
                else -> invalid()
            }
            if (!folded && i > 0) result.append('\n')
            if (folded && part.isEmpty()) result.append('\n')
            if (folded && part.isNotEmpty() && previousHasText) result.append(' ')
            result.append(part)
            previousHasText = part.isNotEmpty()
        }
        val text = result.trimEnd('\n').toString()
        return Scalar(if (strip || text.isEmpty()) text else "$text\n", "block")
    }

    private fun readToml() {
        var table: String? = null
        while (next < lines.size) {
            val line = lines[next++]
            if (line.text.all { it.horizontal() } || line.text.startsWith('#')) continue
            if (line.text.startsWith('[')) {
                val name = tableHeader.matchEntire(line.text)?.groupValues?.get(1) ?: invalid()
                table?.let { finishField(it, line.start) }
                table = name
                add(name, Field(line.start, line.end, Opaque))
                continue
            }
            val equal = line.text.indexOf('=')
            if (equal < 0) invalid()
            val name = line.text.substring(0, equal).trimEnd(' ', '\t')
            if (!tomlKey.matches(name)) invalid()
            val cursor = cursorFor(line.text.substring(equal + 1))
            val parsed = value(cursor, 0)
            val key = table?.let { "$it.$name" } ?: name
            add(key, Field(line.start, lines[next - 1].end, parsed))
        }
        table?.let { finishField(it, closingStart) }
    }

    private fun value(cursor: Cursor, indent: Int): Value {
        val decorated = format == Format.YAML && cursor.consumeYamlProperties()
        if (decorated && cursor.atCommentOrEnd()) return Opaque
        if (!cursor.accept('[')) {
            val parsed = cursor.atom(inArray = false)
            cursor.requireEnd()
            return if (decorated) Opaque else parsed
        }
        val items = mutableListOf<Scalar>()
        var row = cursor
        var needsComma = false
        while (true) {
            if (row.atCommentOrEnd(tokenStart = !needsComma)) {
                val more = lines.getOrNull(next++) ?: invalid()
                if (format == Format.YAML && more.text.isNotEmpty() && more.indent <= indent) invalid()
                row = cursorFor(more.text)
            } else if (row.accept(']')) {
                row.requireEnd()
                return if (decorated) Opaque else Items(items, "inline")
            } else if (needsComma) {
                if (!row.accept(',')) invalid()
                needsComma = false
            } else {
                items += row.atom(inArray = true) as? Scalar ?: invalid()
                needsComma = true
            }
        }
    }
}

private fun Char.horizontal() = this == ' ' || this == '\t'

/** Token cursor for one physical line. Only the array reader can request another line. */
private class Cursor(
    private val source: String,
    private val format: Format,
    private val anchors: MutableSet<String>,
) {
    private var pos = 0
    val current: Char? get() = source.getOrNull(pos)

    init { skipSpaces() }

    fun take(): Char = source.getOrNull(pos++) ?: invalid()

    fun accept(c: Char): Boolean {
        if (current != c) return false
        pos++
        return true
    }

    private fun skipSpaces() {
        while (current?.horizontal() == true) pos++
    }

    private fun comment(): Boolean = current == '#' &&
        (format == Format.TOML || pos == 0 || source[pos - 1].horizontal())

    fun atCommentOrEnd(tokenStart: Boolean = false): Boolean {
        skipSpaces()
        return current == null || comment() || tokenStart && current == '#'
    }

    fun requireEnd() {
        if (!atCommentOrEnd()) invalid()
    }

    fun atom(inArray: Boolean, mapKey: Boolean = false): Value {
        if (atCommentOrEnd(tokenStart = true)) invalid()
        when (current) {
            '\'', '"' -> return quoted()
            '[' -> invalid()
            '{' -> {
                if (format != Format.YAML || inArray) invalid()
                skipFlowMap()
                return Opaque
            }
            '&', '*', '!' -> invalid()
            else -> Unit
        }
        val start = pos
        while (current != null && !comment()) {
            if (inArray && source[pos] in ",]}") break
            if (inArray && source[pos] in "[{") invalid()
            if (mapKey && current == ':') {
                val following = source.getOrNull(pos + 1)
                if (following == null || following.horizontal() || following in ",[]{}") break
            }
            pos++
        }
        val text = source.substring(start, pos).trimEnd(' ', '\t')
        if (text.isEmpty()) invalid()
        if (format == Format.TOML) {
            if (!tomlBare(text)) invalid()
        } else {
            if (text.first() in ",]}%@\u0060|>" || yamlMappingColon.containsMatchIn(text)) invalid()
            if (text.first() in "-?:" && (text.length == 1 || text[1].horizontal())) invalid()
        }
        return Scalar(text, "plain")
    }

    // Anchors, aliases and tagged values are preserved but never exposed as scalars.
    fun consumeYamlProperties(inFlow: Boolean = false): Boolean {
        var anchor = false
        var tag = false
        while (current == '&' || current == '*' || current == '!') {
            val marker = take()
            when (marker) {
                '!' -> {
                    if (tag) invalid()
                    readTag()
                    tag = true
                }
                '&' -> {
                    if (anchor) invalid()
                    anchors.add(readPropertyName().ifEmpty { invalid() })
                    anchor = true
                }
                '*' -> if (anchor || tag || readPropertyName() !in anchors) invalid()
            }
            val endsAtSeparator = marker != '!' && inFlow && atFlowSeparator()
            if (current != null && !source[pos].horizontal() && !endsAtSeparator) invalid()
            val noValue = atCommentOrEnd() || inFlow && atFlowSeparator()
            if (marker == '*') {
                if (!noValue) invalid()
                return true
            }
            if (noValue) break
        }
        return anchor || tag
    }

    private fun atFlowSeparator() = current == ',' || current == '}' || current == ']'

    private fun readPropertyName(): String {
        val start = pos
        while (pos < source.length && !source[pos].horizontal() && source[pos] !in ",[]{}") pos++
        return source.substring(start, pos)
    }

    private fun readTag() {
        if (accept('<')) {
            val start = pos
            while (current != null && current != '>' && !source[pos].horizontal()) pos++
            val name = source.substring(start, pos)
            validateTagUri(name)
            if (!accept('>')) invalid()
            if (name.startsWith('!')) {
                if (name.length == 1) invalid()
            } else {
                try {
                    if (!URI(name).isAbsolute) invalid()
                } catch (_: URISyntaxException) {
                    invalid()
                }
            }
        } else {
            val standard = accept('!')
            val suffix = readPropertyName()
            // Named handles need a %TAG directive, outside this header grammar.
            if ('!' in suffix) invalid()
            if (standard || suffix.isNotEmpty()) validateTagUri(suffix)
        }
    }

    private class FlowCollection(val closer: Char) {
        val keys = if (closer == '}') mutableSetOf<String>() else null
        var needsComma = false
    }

    // Validate opaque collections before exposing any other root field for editing.
    // Each level owns its separators and duplicate-key check, including nested maps.
    private fun skipFlowMap() {
        val levels = ArrayDeque<FlowCollection>()
        take()
        levels.addLast(FlowCollection('}'))
        while (levels.isNotEmpty()) {
            val level = levels.last()
            if (atCommentOrEnd(tokenStart = !level.needsComma)) invalid()
            if (accept(level.closer)) {
                levels.removeLast()
                continue
            }
            if (level.needsComma) {
                if (!accept(',')) invalid()
                level.needsComma = false
                continue
            }
            level.needsComma = true
            if (level.keys != null) {
                val key = atom(inArray = true, mapKey = true) as? Scalar ?: invalid()
                // Plain numeric, boolean and null keys can have several equivalent spellings.
                // Limit plain map keys to string identifiers; quoted keys stay literal.
                if (key.style == "plain" && !isYamlStringKey(key.text)) invalid()
                if (!level.keys.add(key.text)) invalid()
                skipSpaces()
                if (!accept(':')) continue  // A scalar key without a value denotes null.
                skipSpaces()
                if (current == ',' || current == '}') continue
            }
            if (consumeYamlProperties(inFlow = true) && atFlowSeparator()) continue
            when {
                accept('{') -> levels.addLast(FlowCollection('}'))
                accept('[') -> levels.addLast(FlowCollection(']'))
                else -> atom(inArray = true)
            }
        }
    }

    private fun quoted(): Scalar {
        val quote = take()
        val value = StringBuilder()
        while (current != null) {
            val c = take()
            when {
                c == quote -> {
                    if (format == Format.YAML && quote == '\'' && accept('\'')) {
                        value.append('\'')
                    } else {
                        return Scalar(value.toString(), if (quote == '\'') "single" else "double")
                    }
                }
                c == '\\' && quote == '"' -> value.append(escape())
                else -> value.append(c)
            }
        }
        invalid()
    }

    private fun escape(): Char = when (val c = take()) {
        '"', '\\' -> c
        '/' -> if (format == Format.YAML) c else invalid()
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> {
            var code = 0
            repeat(4) {
                val digit = take()
                if (digit !in '0'..'9' && digit !in 'a'..'f' && digit !in 'A'..'F') invalid()
                code = code * 16 + digit.digitToInt(16)
            }
            val char = code.toChar()
            if (char.isSurrogate()) invalid()
            char
        }
        else -> invalid()
    }
}

private val yamlMappingColon = Regex(""":(?:[ \t]|$)""")
private val yamlTypedWords = setOf(
    "null", "Null", "NULL",
    "true", "True", "TRUE", "false", "False", "FALSE",
    "yes", "Yes", "YES", "no", "No", "NO", "y", "Y", "n", "N",
    "on", "On", "ON", "off", "Off", "OFF",
)
private fun isYamlStringKey(key: String) = yamlKey.matches(key) && key !in yamlTypedWords

private val validTagUri = Regex("""(?:[A-Za-z0-9_~!$&'()*+,;=:/?#@.\[\]-]|%[A-Fa-f0-9]{2})++""")
private val encodedOctets = Regex("""(?:%[0-9A-Fa-f]{2})++""")

private fun validateTagUri(uri: String) {
    if (!validTagUri.matches(uri)) invalid()
    for (run in encodedOctets.findAll(uri)) {
        val text = run.value
        val bytes = ByteArray(text.length / 3) { i ->
            val pos = 3 * i + 1
            ((text[pos].digitToInt(16) shl 4) + text[pos + 1].digitToInt(16)).toByte()
        }
        if (FrontMatter.decode(bytes) == null) invalid()
    }
}

private val decimal = """(?:0|[1-9](?:_?[0-9])*+)"""
private val digits = """[0-9](?:_?[0-9])*+"""
private val number = Regex("""[+-]?(?:$decimal(?:\.$digits)?(?:[eE][+-]?$digits)?|inf|nan)""")
private val radixInteger = Regex("""(?:0x[0-9a-fA-F](?:_?[0-9a-fA-F])*+|0o[0-7](?:_?[0-7])*+|0b[01](?:_?[01])*+)""")
private val clock = """(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](?:\.[0-9]++)?"""
private val localTime = Regex(clock)
private val dateTime = Regex("""([0-9]{4})-([0-9]{2})-([0-9]{2})(?:[Tt ]$clock(?:[Zz]|[+-](?:[01][0-9]|2[0-3]):[0-5][0-9])?)?""")

private fun tomlBare(text: String): Boolean {
    if (text == "true" || text == "false" || number.matches(text) || radixInteger.matches(text) || localTime.matches(text)) return true
    val match = dateTime.matchEntire(text) ?: return false
    val (year, month, day) = match.destructured
    return try {
        LocalDate.of(year.toInt(), month.toInt(), day.toInt())
        true
    } catch (_: DateTimeException) {
        false
    }
}
