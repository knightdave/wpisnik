package pl.rycerz.wpisnik.core.post

import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.DateTimeException
import java.time.LocalDate

/** An immutable Markdown header, including both delimiter lines. Edits splice only the affected span. */
class FrontMatter private constructor(
    val format: Format,
    val text: String,
    private val closingStart: Int,
    private val fields: Map<String, Field>,
    private val tomlTrivia: List<Span>,
    private val aliasedFields: Set<String>,
) {
    enum class Format { YAML, TOML }
    data class Parsed(val frontMatter: FrontMatter, val body: String)

    val keys: List<String> get() = fields.keys.toList()
    internal val valueKeys: List<String> get() = fields.mapNotNull { (key, field) -> if (field.value === Table) null else key }
    fun scalar(key: String): String? = (fields[key]?.value as? Scalar)?.text
    fun list(key: String): List<String>? = (fields[key]?.value as? Items)?.elements?.map { it.text }
    fun style(key: String): String? = fields[key]?.value?.style
    internal fun spanText(key: String): String? = fields[key]?.let { text.substring(it.start, it.end) }

    private val openingEnd = text.indexOf('\n') + 1
    private val eol = if (text[openingEnd - 2] == '\r') "\r\n" else "\n"

    fun with(key: String, value: String): FrontMatter = write(key) { name, old ->
        val scalar = old as? Scalar
        when (format) {
            Format.YAML -> "$name: ${renderYamlScalar(value, yamlScalarQuote(value, scalar))}$eol"
            Format.TOML -> "$name = ${renderTomlScalar(value, tomlQuote(value, scalar))}$eol"
        }
    }

    fun withList(key: String, values: List<String>): FrontMatter = write(key) { name, old ->
        val items = old as? Items
        val first = items?.elements?.firstOrNull()
        when (format) {
            Format.YAML -> {
                val prefix = items?.blockPrefix
                renderYamlList(name, values, first?.quote, prefix == null, prefix.orEmpty(), eol)
            }
            Format.TOML -> {
                val array = if (first?.style == "plain") {
                    renderTomlArray(values) { tomlQuote(it, first) }
                } else {
                    renderTomlArray(values, first?.quote ?: '"')
                }
                "$name = $array$eol"
            }
        }
    }

    /** A missing flag must be inserted as a boolean, including in a TOML table. */
    internal fun withBoolean(key: String, value: String): FrontMatter {
        require(value == "true" || value == "false")
        return write(key) { name, _ ->
            if (format == Format.YAML) "$name: $value$eol" else "$name = $value$eol"
        }
    }

    fun without(key: String): FrontMatter {
        val field = editableField(key) ?: return this
        return splice(field.start, field.end, retainedTomlTrivia(field))
    }

    private fun editableField(key: String): Field? {
        require(key !in aliasedFields) { "Editing this field would change a YAML alias in another field" }
        return fields[key]
    }

    private fun write(key: String, render: (String, Value?) -> String): FrontMatter {
        val field = editableField(key)
        require(field?.value !== Table) { "Cannot set the value of a TOML table" }
        val name = if (format == Format.YAML) key else key.substringAfter('.')
        if (field != null) {
            val replacement = render(name, field.value)
            val comment = field.headComment
            val withComment = if (comment == null) replacement else {
                val suffix = text.substring(comment.start, comment.end - eol.length)
                // A YAML flow comment can start immediately after a comma on the key's line.
                val separation = if (format == Format.YAML && suffix.startsWith('#')) " " else ""
                val lineEnd = replacement.indexOf(eol)
                replacement.replaceRange(lineEnd, lineEnd, separation + suffix)
            }
            return splice(field.start, field.end, withComment + retainedTomlTrivia(field, except = comment))
        }
        if (format == Format.YAML) {
            require(isYamlStringKey(key)) { "Invalid YAML key" }
            return splice(closingStart, closingStart, render(name, null))
        }
        require(tomlKey.matches(name)) { "Invalid TOML key" }
        if (name == key) {
            val end = fields.entries.lastOrNull { (k, f) -> '.' !in k && f.value !== Table }?.value?.end ?: openingEnd
            return splice(end, end, render(name, null))
        }
        val tableName = key.substringBefore('.')
        require(tomlKey.matches(tableName)) { "Invalid TOML table name" }
        val table = fields[tableName]
        require(table == null || table.value === Table) { "TOML table name conflicts with a root key" }
        val end = table?.end ?: closingStart
        val header = if (table == null) "[$tableName]$eol" else ""
        return splice(end, end, header + render(name, null))
    }

    // Comments inside a TOML array or table are trivia, not part of its value. When a
    // container disappears, comments from its lines remain in order on their own lines.
    private fun retainedTomlTrivia(field: Field, except: Span? = null): String = buildString {
        for (span in tomlTrivia) {
            if (span.start >= field.end) break
            if (span.start >= field.start && span != except) append(text, span.start, span.end)
        }
    }

    private fun splice(start: Int, end: Int, replacement: String): FrontMatter {
        val edited = text.replaceRange(start, end, replacement)
        if (edited == text) return this
        return requireNotNull(parse(edited)) { "Edit would leave unreadable front matter" }.frontMatter
    }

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
                    val reader = HeaderReader(lines, start, format)
                    val fields = try {
                        reader.read()
                    } catch (_: InvalidHeader) {
                        return null
                    }
                    val header = FrontMatter(format, file.substring(0, end), start, fields, reader.tomlTrivia, reader.aliasedFields)
                    return Parsed(header, file.substring(end))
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
private data class Scalar(val text: String, override val style: String) : Value {
    val quote: Char? get() = when (style) {
        "single" -> '\''
        "double" -> '"'
        else -> null
    }
}
private data class Items(val elements: List<Scalar>, val blockPrefix: String? = null) : Value {
    override val style: String get() = (if (blockPrefix == null) "inline " else "block ") +
        (elements.firstOrNull()?.style ?: "plain")
}
private object Opaque : Value { override val style: String? = null }
private object Table : Value { override val style: String? = null }
private data class Span(val start: Int, val end: Int)
private data class Field(val start: Int, val end: Int, val value: Value, val headComment: Span? = null)
private data class Line(val start: Int, val end: Int, val text: String) {
    val indent: Int = text.indexOfFirst { it != ' ' }.let { if (it < 0) text.length else it }

    fun trailingComment(cursor: Cursor): Span? = cursor.commentLength()?.let { Span(start + text.length - it, end) }
}

private fun validLine(text: String, format: Format): Boolean {
    var i = 0
    while (i < text.length) {
        val c = text[i++]
        if (c.isHighSurrogate()) {
            if (i == text.length || !text[i++].isLowSurrogate()) return false
        } else if (c.isLowSurrogate() || c < ' ' && c != '\t' || c == '\u007f') {
            return false
        } else if (format == Format.YAML && c != '\t' && c.frontMatterControl()) {
            return false
        }
    }
    return format != Format.YAML || text.trimStart(' ').firstOrNull() != '\t'
}

private val yamlKey = Regex("[A-Za-z_][A-Za-z0-9_-]*")
private val tomlKey = Regex("[A-Za-z0-9_-]+")
private val tableHeader = Regex("""\[([A-Za-z0-9_-]+)][ \t]*(?:#[^\r\n]*)?""")

// Each alias refers to the latest declaration of its name at that point in the document.
private class YamlAnchors {
    lateinit var currentField: String
    private val owners = mutableMapOf<String, String>()
    private val usedElsewhere = mutableSetOf<String>()
    val aliasedFields: Set<String> get() = usedElsewhere

    fun declare(name: String) {
        owners[name] = currentField
    }

    fun reference(name: String) {
        val owner = owners[name] ?: invalid()
        if (owner != currentField) usedElsewhere.add(owner)
    }
}

private class HeaderReader(
    private val lines: List<Line>,
    private val closingStart: Int,
    private val format: Format,
) {
    private val fields = linkedMapOf<String, Field>()
    private val trivia = mutableListOf<Span>()
    val tomlTrivia: List<Span> get() = trivia
    private val anchors = YamlAnchors()
    val aliasedFields: Set<String> get() = anchors.aliasedFields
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
            if (level.indent == 0) anchors.currentField = key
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
            if (level.indent == 0) add(key, Field(line.start, fieldEnd, value, line.trailingComment(cursor)))
        }
        while (levels.size > 1) closeMapping()
    }

    private fun Line.isListItem(): Boolean =
        text.startsWith("- ", indent) || text.substring(indent) == "-"

    private fun Line.isCommentInside(parentIndent: Int): Boolean =
        indent > parentIndent && text.getOrNull(indent) == '#'

    private fun blockList(indent: Int, parentIndent: Int): Value {
        val firstItem = lines[next].text
        val prefix = firstItem.take(indent + 1) + firstItem.drop(indent + 1).takeWhile { it.horizontal() }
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
        return if (opaque) Opaque else Items(items, prefix)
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
            val content = line.text.trimStart(' ', '\t')
            if (content.isEmpty() || content.startsWith('#')) {
                trivia += Span(line.start, line.end)
                continue
            }
            if (line.text.startsWith('[')) {
                val name = tableHeader.matchEntire(line.text)?.groupValues?.get(1) ?: invalid()
                table?.let { finishField(it, line.start) }
                table = name
                line.trailingComment(cursorFor(line.text.substring(name.length + 2)))?.let { trivia += it }
                add(name, Field(line.start, line.end, Table))
                continue
            }
            val equal = line.text.indexOf('=')
            if (equal < 0) invalid()
            val name = line.text.substring(0, equal).trimEnd(' ', '\t')
            if (!tomlKey.matches(name)) invalid()
            val cursor = cursorFor(line.text.substring(equal + 1))
            val parsed = value(cursor, 0, tomlLine = line)
            val key = table?.let { "$it.$name" } ?: name
            add(key, Field(line.start, lines[next - 1].end, parsed, line.trailingComment(cursor)))
        }
        table?.let { finishField(it, closingStart) }
    }

    private fun keepTomlTrivia(line: Line, cursor: Cursor) {
        val span = if (line.text.all { it.horizontal() }) Span(line.start, line.end) else line.trailingComment(cursor)
        if (span != null) trivia += span
    }

    private fun value(cursor: Cursor, indent: Int, tomlLine: Line? = null): Value {
        val decorated = format == Format.YAML && cursor.consumeYamlProperties()
        if (decorated && cursor.atCommentOrEnd()) return Opaque
        if (!cursor.accept('[')) {
            val parsed = cursor.atom(inArray = false)
            cursor.requireEnd()
            tomlLine?.let { keepTomlTrivia(it, cursor) }
            return if (decorated) Opaque else parsed
        }
        val items = mutableListOf<Scalar>()
        var row = cursor
        var rowLine = tomlLine
        var needsComma = false
        while (true) {
            if (row.atCommentOrEnd(tokenStart = !needsComma)) {
                rowLine?.let { keepTomlTrivia(it, row) }
                val more = lines.getOrNull(next++) ?: invalid()
                if (format == Format.YAML && more.text.isNotEmpty() && more.indent <= indent) invalid()
                row = cursorFor(more.text)
                rowLine = if (tomlLine == null) null else more
            } else if (row.accept(']')) {
                row.requireEnd()
                rowLine?.let { keepTomlTrivia(it, row) }
                return if (decorated) Opaque else Items(items)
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
    private val anchors: YamlAnchors,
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

    // Called after reading this line's tokens, so a '#' in a quoted value is never trivia.
    fun commentLength(): Int? {
        if (current != '#') return null
        var start = pos
        while (start > 0 && source[start - 1].horizontal()) start--
        return source.length - start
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
            if (tomlType(text) == null) invalid()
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
                    anchors.declare(readPropertyName().ifEmpty { invalid() })
                    anchor = true
                }
                '*' -> {
                    if (anchor || tag) invalid()
                    anchors.reference(readPropertyName())
                }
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

// Reject anything a supported schema might interpret as something other than a string.
// This includes invalid or ambiguous spellings, not just constructible literals.
private val yamlSpecialFloat = Regex("""[+-]?\.(?:inf|Inf|INF)|\.(?:nan|NaN|NAN)""")
private val yamlNumberHazard = Regex(
    """[+-]?(?:(?:\.[0-9_]*+|[0-9][0-9_]*+(?:\.[0-9_]*+)?)(?:[eE][+-]?[0-9_]++)?|[eE][+-]?[0-9]++|0[xX][0-9a-fA-F_]++|0[oO][0-7_]++|0[bB][01_]++)""",
)
private val yamlSexagesimal = Regex("""[+-]?[0-9][0-9_]*+(?::[0-5]?[0-9])++(?:\.[0-9_]*+)?""")
private val yamlTimestampHazard = Regex("""[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}(?:[Tt ][\s\S]*)?""")

private fun yamlNonDateTypeHazard(value: String): Boolean = when (value.lowercase()) {
    "true", "false", "yes", "no", "on", "off", "y", "n" -> true
    else -> value == "null" || value == "Null" || value == "NULL" || value == "~" || value == "<<" || value == "=" ||
        yamlNumberHazard.matches(value) || yamlSpecialFloat.matches(value) || yamlSexagesimal.matches(value)
}

private fun yamlImplicitTypeHazard(value: String) = yamlNonDateTypeHazard(value) || yamlTimestampHazard.matches(value)

// For an existing plain scalar the syntax is already known. Keep ambiguous
// numbers/dates separate, but a word with ordinary text after a date is a string.
private val yamlTimestampSpelling = Regex(
    """[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}(?:(?:[Tt]|[ \t]++)[0-9]{1,2}:[0-9]{1,2}:[0-9]{1,2}(?:\.[0-9]*+)?(?:[ \t]*+(?:[Zz]|[+-][0-9]{1,2}(?::?[0-9]{2})?))?)?""",
)

internal fun yamlPlainString(value: String): Boolean = when {
    value.all { it.isLetter() } -> value !in yamlTypedWords
    else -> !yamlNonDateTypeHazard(value) && !yamlTimestampSpelling.matches(value)
}

// Positive evidence for retaining a plain typed scalar. Each case has a consistent
// type profile in YAML 1.1 and YAML 1.2 Core and JSON. CORE_* are strings in JSON;
// LEGACY_BOOLEAN, DATE and TIMESTAMP are typed only in 1.1.
private enum class YamlLiteral {
    BOOLEAN, CORE_BOOLEAN, LEGACY_BOOLEAN, NULL, CORE_NULL,
    INTEGER, CORE_INTEGER, GROUPED_INTEGER, FLOAT, CORE_FLOAT, EXPONENT, CORE_EXPONENT,
    DATE, TIMESTAMP, SPACED_OFFSET_TIMESTAMP, COMPACT_OFFSET_TIMESTAMP,
}

private val yamlCoreBoolean = Regex("True|TRUE|False|FALSE")
private val yamlLegacyBoolean = Regex("yes|Yes|YES|no|No|NO|on|On|ON|off|Off|OFF")
private const val yamlDecimal = "(?:0|[1-9][0-9]*+)"
private val yamlJsonNumberStart = Regex("-?[0-9]")
private val yamlIntegerLiteral = Regex("[+-]?$yamlDecimal")
private val yamlGroupedInteger = Regex("""[+-]?[1-9](?:_?[0-9])*+""")
private val yamlExponent = Regex("""[+-]?(?:$yamlDecimal(?:\.[0-9]*+)?|\.[0-9]++)[eE][+-]?[0-9]++""")
private val yamlHexLiteral = Regex("0x[0-9a-fA-F]++")
private val yamlFloatLiteral = Regex("""(?:[+-]?$yamlDecimal\.[0-9]*+|\.[0-9]++)(?:[eE][+-][0-9]++)?""")
private const val yamlDateDigits = "[0-9]{4}-[0-9]{2}-[0-9]{2}"
private val yamlDateLiteral = Regex(yamlDateDigits)
private const val yamlDateClock = """$yamlDateDigits[Tt ](?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](?:\.[0-9]++)?"""
private const val yamlOffsetHour = """[+-](?:[01][0-9]|2[0-3])"""
// npm's YAML 1.1 timestamp loader treats a nonzero offset below 30 minutes as hours.
private const val yamlPortableOffset = """[+-](?:00:(?:00|[3-5][0-9])|(?:0[1-9]|1[0-9]|2[0-3]):[0-5][0-9])"""
private val yamlDateTimeLiteral = Regex("""$yamlDateClock(?:Z|$yamlPortableOffset)?""")
private val yamlSpacedOffset = Regex("""$yamlDateClock +(?:Z|$yamlPortableOffset)""")
private val yamlCompactOffset = Regex("""$yamlDateClock +${yamlOffsetHour}[0-5][0-9]""")
private val yamlExactIntegerRange = -9_007_199_254_740_991L..9_007_199_254_740_991L // Also exact in JS loaders.

private fun fitsYamlInteger(digits: String, radix: Int = 10): Boolean {
    val number = digits.toLongOrNull(radix) ?: return false
    return number in yamlExactIntegerRange
}

private fun yamlLiteralType(value: String): YamlLiteral? = when {
    value == "true" || value == "false" -> YamlLiteral.BOOLEAN
    yamlCoreBoolean.matches(value) -> YamlLiteral.CORE_BOOLEAN
    yamlLegacyBoolean.matches(value) -> YamlLiteral.LEGACY_BOOLEAN
    value == "null" -> YamlLiteral.NULL
    value == "Null" || value == "NULL" || value == "~" -> YamlLiteral.CORE_NULL
    yamlIntegerLiteral.matches(value) && fitsYamlInteger(value) ->
        if (value.startsWith('+')) YamlLiteral.CORE_INTEGER else YamlLiteral.INTEGER
    yamlHexLiteral.matches(value) && fitsYamlInteger(value.substring(2), 16) -> YamlLiteral.CORE_INTEGER
    '_' in value && yamlGroupedInteger.matches(value) && fitsYamlInteger(value.replace("_", "")) ->
        YamlLiteral.GROUPED_INTEGER
    // Test PyYAML's narrower float spelling before exponents that it resolves as strings.
    yamlFloatLiteral.matches(value) && finiteFloatFits(value) ->
        if (yamlJsonNumberStart.matchesAt(value, 0)) YamlLiteral.FLOAT else YamlLiteral.CORE_FLOAT
    yamlExponent.matches(value) && finiteFloatFits(value) ->
        if (yamlJsonNumberStart.matchesAt(value, 0)) YamlLiteral.EXPONENT else YamlLiteral.CORE_EXPONENT
    yamlSpecialFloat.matches(value) -> when (value) {
        ".inf", "-.inf", ".nan" -> YamlLiteral.FLOAT
        else -> YamlLiteral.CORE_FLOAT
    }
    yamlDateLiteral.matches(value) && validYamlCalendarDate(value) -> YamlLiteral.DATE
    yamlDateTimeLiteral.matches(value) && validYamlCalendarDate(value.take(10)) -> YamlLiteral.TIMESTAMP
    yamlSpacedOffset.matches(value) && validYamlCalendarDate(value.take(10)) -> YamlLiteral.SPACED_OFFSET_TIMESTAMP
    yamlCompactOffset.matches(value) && validYamlCalendarDate(value.take(10)) -> YamlLiteral.COMPACT_OFFSET_TIMESTAMP
    else -> null
}

/** True for a formatted ISO date or timestamp that YAML 1.1 loaders can read without changing it. */
internal fun portableYamlDate(value: String): Boolean = when (yamlLiteralType(value)) {
    YamlLiteral.DATE, YamlLiteral.TIMESTAMP -> true
    else -> false
}

private fun validYamlCalendarDate(value: String): Boolean = try {
    LocalDate.parse(value).year >= 100 // JS YAML 1.1 loaders map years 0000..0099 into the 1900s.
} catch (_: DateTimeException) {
    false
}

private fun Char.frontMatterControl() = this < ' ' || this in '\u007f'..'\u009f' ||
    this == '\u2028' || this == '\u2029' || this == '\ufffe' || this == '\uffff'

internal fun String.hasPairedSurrogates() = indices.all { i ->
    when {
        this[i].isHighSurrogate() -> getOrNull(i + 1)?.isLowSurrogate() == true
        this[i].isLowSurrogate() -> getOrNull(i - 1)?.isHighSurrogate() == true
        else -> true
    }
}

private fun yamlStructureSafe(value: String) = value.isNotEmpty() &&
    value.first() !in " -?:,[]{}#&*!|>%@\u0060" && value.last() != ' ' &&
    value.none { it.frontMatterControl() || it == '\'' || it == '"' } &&
    !yamlMappingColon.containsMatchIn(value) && " #" !in value && value.hasPairedSurrogates()

internal fun yamlPlainSafe(value: String): Boolean = yamlStructureSafe(value) && !yamlImplicitTypeHazard(value)

private fun yamlCanRetainPlain(old: String, value: String): Boolean {
    if (!yamlStructureSafe(value)) return false
    if (!yamlImplicitTypeHazard(value) && !yamlImplicitTypeHazard(old)) return true
    val type = yamlLiteralType(value)
    return type != null && type == yamlLiteralType(old)
}

private fun yamlScalarQuote(value: String, old: Scalar?): Char? = when (old?.style) {
    "single", "double" -> old.quote
    "plain" -> if (yamlCanRetainPlain(old.text, value)) null else '\''
    else -> if (yamlPlainSafe(value)) null else '"'
}

internal fun renderYamlScalar(value: String, quote: Char?): String = renderScalar(value, quote, yaml = true)

internal fun renderYamlList(key: String, values: List<String>, quote: Char?, inline: Boolean, prefix: String, eol: String): String {
    if (values.isEmpty()) return "$key: []$eol"
    fun item(value: String): String {
        val safeQuote = quote ?: if (yamlPlainSafe(value) && value.none { it in ",[]{}" }) null else '\''
        return renderYamlScalar(value, safeQuote)
    }
    return if (inline) {
        values.joinToString(", ", "$key: [", "]$eol") { item(it) }
    } else buildString {
        append(key).append(':').append(eol)
        for (value in values) append(prefix).append(item(value)).append(eol)
    }
}

internal fun renderTomlScalar(value: String, quote: Char?): String = renderScalar(value, quote, yaml = false)

internal fun renderTomlArray(values: List<String>, quote: Char?): String = renderTomlArray(values) {
    quote ?: if (tomlWritableType(it) != null) null else '"'
}

private fun renderTomlArray(values: List<String>, quoteFor: (String) -> Char?): String =
    values.joinToString(", ", "[", "]") { renderTomlScalar(it, quoteFor(it)) }

private fun renderScalar(value: String, quote: Char?, yaml: Boolean): String {
    require(value.hasPairedSurrogates()) { "Front matter value has an unpaired surrogate" }
    val needsDouble = value.any { it.frontMatterControl() } || (!yaml && quote == '\'' && '\'' in value)
    return when (if (needsDouble) '"' else quote) {
        null -> value
        '\'' -> "'" + (if (yaml) value.replace("'", "''") else value) + "'"
        '"' -> buildString {
            append('"')
            for (c in value) when (c) {
                '\\', '"' -> append('\\').append(c)
                '\n' -> append("\\n")
                '\t' -> append("\\t")
                '\r' -> append("\\r")
                else -> if (c.frontMatterControl()) {
                    append("\\u").append(c.code.toString(16).padStart(4, '0').uppercase())
                } else {
                    append(c)
                }
            }
            append('"')
        }
        else -> throw IllegalArgumentException("Invalid front matter quote")
    }
}

private enum class TomlType { BOOLEAN, INTEGER, FLOAT, DATE_TIME, TIME }

private val decimal = """(?:0|[1-9](?:_?[0-9])*+)"""
private val digits = """[0-9](?:_?[0-9])*+"""
private val tomlInteger = Regex("""[+-]?$decimal""")
private val tomlFloat = Regex("""[+-]?$decimal(?:\.$digits(?:[eE][+-]?$digits)?|[eE][+-]?$digits)""")
private val specialFloat = Regex("""[+-]?(?:inf|nan)""")
private val radixInteger = Regex("""(?:0x[0-9a-fA-F](?:_?[0-9a-fA-F])*+|0o[0-7](?:_?[0-7])*+|0b[01](?:_?[01])*+)""")
private val clock = """(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](?:\.[0-9]++)?"""
private val localTime = Regex(clock)
private val dateTime = Regex("""([0-9]{4})-([0-9]{2})-([0-9]{2})(?:[Tt ]$clock(?:[Zz]|[+-](?:[01][0-9]|2[0-3]):[0-5][0-9])?)?""")

private fun tomlType(text: String): TomlType? = when {
    text == "true" || text == "false" -> TomlType.BOOLEAN
    tomlInteger.matches(text) || radixInteger.matches(text) -> TomlType.INTEGER
    tomlFloat.matches(text) || specialFloat.matches(text) -> TomlType.FLOAT
    localTime.matches(text) -> TomlType.TIME
    validTomlDate(text) -> TomlType.DATE_TIME
    else -> null
}

private fun validTomlDate(text: String): Boolean {
    val match = dateTime.matchEntire(text) ?: return false
    val (year, month, day) = match.destructured
    return try {
        LocalDate.of(year.toInt(), month.toInt(), day.toInt())
        true
    } catch (_: DateTimeException) {
        false
    }
}

// The reader also accepts radix integers, inf/nan, local times and lower-case date-time separators.
private fun tomlWritableType(value: String): TomlType? = when {
    value == "true" || value == "false" -> TomlType.BOOLEAN
    tomlInteger.matches(value) && value.replace("_", "").toLongOrNull() != null -> TomlType.INTEGER
    tomlFloat.matches(value) && finiteFloatFits(value) -> TomlType.FLOAT
    't' !in value && 'z' !in value && validTomlDate(value) -> TomlType.DATE_TIME
    else -> null
}

private fun finiteFloatFits(value: String): Boolean {
    val normalized = value.replace("_", "")
    val number = normalized.toDoubleOrNull() ?: return false
    if (!number.isFinite()) return false
    // A nonzero significand can underflow to zero when converted to a Double.
    return number != 0.0 || normalized.takeWhile { it != 'e' && it != 'E' }.none { it in '1'..'9' }
}

private fun tomlQuote(value: String, old: Scalar?): Char? {
    if (old?.style != "plain") return old?.quote ?: '"'
    val type = tomlWritableType(value)
    return if (type != null && type == tomlType(old.text)) null else '"'
}
