package pl.rycerz.wpisnik.core.post

import java.nio.charset.CharacterCodingException
import java.time.DateTimeException
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.Serializable
import pl.rycerz.wpisnik.core.git.Change
import pl.rycerz.wpisnik.core.git.validateWritePaths
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.Field
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.core.site.SiteProfile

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

    sealed interface Problem {
        data object Empty : Problem
        data class Missing(val kind: String) : Problem                       // "title", "description" or "language"
        data class TitleTooLong(val limit: Int, val length: Int) : Problem   // UTF-16 units
        data object BadTitleLimit : Problem                                  // stored titleLimit below 4
        data object DraftNotOffered : Problem
        data object UnknownFolder : Problem
        data object Unrenderable : Problem
    }

    /** The part of a folder that decides file names; carried with a queued post so its name never depends on later profile edits. */
    @Serializable
    data class Layout(val folder: String, val fileName: String, val bundle: Boolean)

    /** Plain class: the bytes compare by identity. draftRule: the folder's rule when the post is a Draft, else null. */
    class Prepared(val layout: Layout, val renderedPath: String, val bytes: ByteArray, val message: String,
        val title: String, val draftRule: DraftRule?, val photos: List<PreparedPhoto> = emptyList())

    private const val MIN_TITLE_LIMIT = 4
    private const val MAX_SUFFIX = 999
    private val requiredKinds = setOf("title", "description", "language")
    private val placeholders = listOf("{slug}", "{yyyy}", "{mm}", "{dd}")

    /** Throws IllegalArgumentException when the folder's stored title limit is below 4. */
    fun newPost(folder: Folder, draft: PostDraft, time: OffsetDateTime): NewPost {
        val limit = folder.titleLimit
        require(limit == null || limit >= MIN_TITLE_LIMIT) { "title limit must be at least $MIN_TITLE_LIMIT, got $limit" }
        val split = PostRules.splitHashtags(draft.text)
        val title = draft.title?.takeIf { it.isNotBlank() }?.trim()
            ?: PostRules.autoTitle(split.body, limit ?: PostRules.DEFAULT_TITLE_LIMIT)
        val description = draft.description?.takeIf { it.isNotBlank() }?.trim() ?: PostRules.autoDescription(split.body)
        val language = draft.language?.takeIf { it.isNotBlank() }
        return NewPost(title, description, split.tags, language, draft.draft, time, split.body)
    }

    /** What the site would reject, in a fixed order; empty when the post can be prepared. Never throws. */
    fun validate(profile: SiteProfile, draft: PostDraft, time: OffsetDateTime): List<Problem> = when (val c = check(profile, draft, time)) {
        is Checked.Refused -> c.problems
        is Checked.Valid -> emptyList()
    }

    /** Throws IllegalArgumentException when [validate] reports a problem. */
    fun prepare(profile: SiteProfile, draft: PostDraft, time: OffsetDateTime, used: Set<String> = emptySet()): Prepared {
        return prepared(draft, check(profile, draft, time, used))
    }

    /** The verified edit already separates literal Markdown from front matter tags. */
    internal fun prepareCopy(profile: SiteProfile, draft: PostDraft, copy: NewPost): Prepared =
        prepared(draft, check(profile, draft, copy.time, copy = copy))

    private fun prepared(draft: PostDraft, c: Checked): Prepared {
        require(c is Checked.Valid) { "Post cannot be prepared: ${(c as Checked.Refused).problems}" }
        val layout = Layout(c.folder.path, c.folder.fileName, c.folder.bundle)
        return Prepared(layout, c.path, c.bytes, message("post", c.post.title, layout, c.path), c.post.title,
            if (draft.draft) c.folder.draft else null, c.photos)
    }

    private sealed interface Checked {
        class Refused(val problems: List<Problem>) : Checked
        class Valid(val folder: Folder, val post: NewPost, val path: String, val bytes: ByteArray,
            val photos: List<PreparedPhoto>) : Checked
    }

    /** The one gate of [validate] and [prepare]: a valid post is derived, rendered and encoded once. */
    private fun check(profile: SiteProfile, draft: PostDraft, time: OffsetDateTime, used: Set<String> = emptySet(),
        copy: NewPost? = null): Checked {
        val folder = profile.folders.firstOrNull { it.path == draft.folder } ?: return Checked.Refused(listOf(Problem.UnknownFolder))
        val limit = folder.titleLimit
        if (limit != null && limit < MIN_TITLE_LIMIT) return Checked.Refused(listOf(Problem.BadTitleLimit))
        val post = copy ?: newPost(folder, draft, time)
        val problems = mutableListOf<Problem>()
        if (post.body.isBlank() && draft.photos.none { it.placement == null }) problems += Problem.Empty
        for (kind in folder.template.map { it.kind }.filter { it in requiredKinds }.distinct()) {
            val value = when (kind) {
                "title" -> post.title
                "description" -> post.description
                else -> post.language
            }
            if (value.isNullOrBlank()) problems += Problem.Missing(kind)
        }
        if (limit != null && post.title.length > limit) problems += Problem.TitleTooLong(limit, post.title.length)
        if (draft.draft && folder.draft == null) problems += Problem.DraftNotOffered
        if (problems.isNotEmpty()) return Checked.Refused(problems)
        val unrenderable = Checked.Refused(listOf(Problem.Unrenderable))
        return try {
            val rendered = render(folder, post)
            val content = PostPhotos.render(profile, draft, post, rendered.path, used)
            val bytes = (rendered.text + content.suffix).encodeToByteArray(throwOnInvalidSequence = true)
            // The publisher's own path rules, so a prepared post is never refused for its name when it is committed.
            val paths = content.files.associate { it.path to byteArrayOf() } + (rendered.path to bytes)
            validateWritePaths(Change("", paths, emptySet(), paths.mapValues { null }, time))
            Checked.Valid(folder, post, rendered.path, bytes, content.files)
        } catch (_: IllegalArgumentException) {
            unrenderable
        } catch (_: DateTimeException) {
            unrenderable                    // a time the folder's date format cannot write
        } catch (_: CharacterCodingException) {
            unrenderable                    // an unpaired surrogate the renderer passed through, as in a field key
        }
    }

    /**
     * The first free name for [renderedPath]: itself, then with -2, -3, ... up to -999 added to the part [layout] makes
     * changeable. A candidate is taken when [taken] holds exactly it, holds one of its ancestor directories as a path, holds
     * a path under it, or, for a bundle, holds anything under its bundle directory. Null when nothing is free.
     */
    fun freePath(layout: Layout, renderedPath: String, taken: Collection<String>): String? {
        val exact = taken.toHashSet()
        val occupiedDirectories = taken.flatMapTo(HashSet()) { ancestors(it) }
        val at = suffixOffset(layout, renderedPath)
        fun free(candidate: String): Boolean =
            candidate !in exact && candidate !in occupiedDirectories && ancestors(candidate).none { it in exact } &&
                (!layout.bundle || candidate.substringBeforeLast('/', "") !in occupiedDirectories)
        if (free(renderedPath)) return renderedPath
        for (n in 2..MAX_SUFFIX) {
            val candidate = renderedPath.substring(0, at) + "-" + n + renderedPath.substring(at)
            if (free(candidate)) return candidate
        }
        return null
    }

    /**
     * "verb: title" on one line. A blank title falls back to the bundle directory's name (bundle [layout]) or the file name
     * without its extension (flat), cleaned the same way, and to "post" when that is blank too.
     */
    fun message(verb: String, title: String, layout: Layout, path: String): String {
        val directory = path.substringBeforeLast('/', "")
        val name = if (layout.bundle) directory.substringAfterLast('/') else path.substringAfterLast('/').let {
            if ('.' in it) it.substringBeforeLast('.') else it
        }
        return "$verb: ${oneLine(title).ifEmpty { oneLine(name) }.ifEmpty { "post" }}"
    }

    /** Control characters become spaces, whitespace runs one space, trimmed. */
    private fun oneLine(text: String): String = buildString {
        for (c in text) append(if (c.isISOControl() || c.isWhitespace()) ' ' else c)
    }.split(' ').filter { it.isNotEmpty() }.joinToString(" ")

    /** The directories above [path], outermost first: "a/b/c.md" gives "a" and "a/b". */
    private fun ancestors(path: String): List<String> =
        path.indices.filter { path[it] == '/' }.map { path.substring(0, it) }

    /** Where -n goes in [renderedPath]: right after the text {slug} produced, else after the bundle directory or before the extension. */
    private fun suffixOffset(layout: Layout, renderedPath: String): Int {
        val slug = layout.fileName.indexOf("{slug}")
        if (slug >= 0) {
            val tail = layout.fileName.substring(slug + "{slug}".length)
            if (placeholders.none { it in tail } && renderedPath.endsWith(tail)) return renderedPath.length - tail.length
        }
        val slash = renderedPath.lastIndexOf('/')
        if (layout.bundle) return slash.coerceAtLeast(0)
        val dot = renderedPath.lastIndexOf('.')
        return if (dot > slash) dot else renderedPath.length
    }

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
