package pl.rycerz.wpisnik.core.post

import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import pl.rycerz.wpisnik.core.site.Field
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.PostFiles

object PostFile {
    data class NewPost(
        val title: String,
        val description: String,
        val tags: List<String>,
        val language: String?,
        val draft: Boolean,
        val time: OffsetDateTime,
        val body: String,
    )

    data class Rendered(val path: String, val text: String)

    private enum class Kind { TITLE, DESCRIPTION, DATE, TAGS, LANGUAGE, CONSTANT, DRAFT }
    private val kinds = Kind.entries.associateBy { it.name.lowercase() }
    private val year = DateTimeFormatter.ofPattern("uuuu", Locale.ROOT)

    fun render(folder: Folder, post: NewPost): Rendered {
        val rule = folder.draft
        require(!post.draft || rule != null) { "This folder has no draft rule" }
        require(post.title.hasPairedSurrogates() && post.description.hasPairedSurrogates() &&
            post.body.hasPairedSurrogates() && post.language?.hasPairedSurrogates() != false &&
            post.tags.all { it.hasPairedSurrogates() }) { "Post has an unpaired surrogate" }
        val toml = when (folder.format) {
            "toml" -> true
            "yaml" -> false
            else -> throw IllegalArgumentException("Unknown front matter format: ${folder.format}")
        }
        val tags = if (folder.languageAsTag && post.language != null && post.tags.none { it.equals(post.language, ignoreCase = true) }) {
            post.tags + post.language
        } else post.tags
        val root = StringBuilder()
        val tables = linkedMapOf<String, StringBuilder>()
        fun write(key: String, line: (String) -> String) {
            if (toml && '.' in key) {
                tables.getOrPut(key.substringBefore('.')) { StringBuilder() }.append(line(key.substringAfter('.')))
            } else {
                root.append(line(key))
            }
        }
        var wroteDraft = false
        for (field in folder.template) {
            val kind = requireNotNull(kinds[field.kind]) { "Unknown template field kind: ${field.kind}" }
            if (rule != null && field.key == rule.key) {
                if (!wroteDraft) {
                    val literal = if (post.draft) rule.hiddenValue else rule.visibleValue
                    write(rule.key) { scalarLine(it, literal, null, toml) }
                    wroteDraft = true
                }
                continue
            }
            if (kind == Kind.TAGS) {
                write(field.key) { tagsLine(it, tags, field.style, toml) }
                continue
            }
            val value = when (kind) {
                Kind.TITLE -> post.title
                Kind.DESCRIPTION -> post.description
                Kind.DATE -> PostDate.format(post.time, field.style.substringAfter(' '))
                Kind.LANGUAGE -> post.language
                Kind.CONSTANT -> field.value
                Kind.DRAFT -> if (rule == null) field.value else null
                Kind.TAGS -> error("Tags are rendered as a list")
            } ?: continue
            write(field.key) { scalarLine(it, value, scalarQuote(field, kind, value, toml), toml) }
        }
        if (post.draft && rule != null && !wroteDraft) {
            write(rule.key) { scalarLine(it, rule.hiddenValue, null, toml) }
        }

        val delimiter = if (toml) "+++" else "---"
        val header = buildString {
            appendLine(delimiter)
            append(root)
            for ((table, lines) in tables) {
                appendLine().append('[').append(table).appendLine("]")
                append(lines)
            }
            appendLine(delimiter)
        }
        require(!toml || FrontMatter.parse(header) != null) { "Template produced invalid TOML front matter" }
        val fileName = folder.fileName
            .replace("{slug}", PostRules.slug(post.title))
            .replace("{yyyy}", year.format(post.time))
            .replace("{mm}", post.time.monthValue.toString().padStart(2, '0'))
            .replace("{dd}", post.time.dayOfMonth.toString().padStart(2, '0'))
        return Rendered(PostFiles.join(folder.path, fileName), "$header\n${post.body}")
    }

    private fun scalarQuote(field: Field, kind: Kind, value: String, toml: Boolean): Char? {
        val style = field.style.substringBefore(' ')
        if (style != "plain") return quote(style)
        if (!toml && kind == Kind.DATE) {
            val format = field.style.substringAfter(' ')
            if (format == "date" || format.startsWith("iso-")) {
                require(portableYamlDate(value)) { "Date cannot be represented as a native YAML timestamp" }
            }
        }
        return when {
            // These kinds explicitly carry literals, not user-supplied strings.
            kind == Kind.DATE || kind == Kind.CONSTANT || kind == Kind.DRAFT -> null
            toml -> '"' // TOML has no plain strings.
            yamlPlainSafe(value) -> null
            else -> '\''
        }
    }

    private fun scalarLine(key: String, value: String, quote: Char?, toml: Boolean): String =
        if (toml) "$key = ${renderTomlScalar(value, quote)}\n" else "$key: ${renderYamlScalar(value, quote)}\n"

    private fun tagsLine(key: String, tags: List<String>, style: String, toml: Boolean): String {
        val items = quote(style.substringAfter(' '))
        // Task 8's TOML writer allows typed literals with a null quote. New tags are always strings.
        return if (toml) "$key = ${renderTomlArray(tags, items ?: '"')}\n"
        else renderYamlList(key, tags, items, style.startsWith("inline "), "  - ", "\n")
    }

    private fun quote(style: String): Char? = when (style) {
        "single" -> '\''
        "double" -> '"'
        "plain" -> null
        else -> throw IllegalArgumentException("Unknown template quote style: $style")
    }
}
