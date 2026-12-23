package pl.rycerz.wpisnik.core.site

import java.time.Instant
import java.util.TreeSet
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Image
import org.commonmark.parser.Parser
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.FrontMatter
import pl.rycerz.wpisnik.core.post.PostDate
import pl.rycerz.wpisnik.core.post.yamlPlainSafe
import pl.rycerz.wpisnik.core.post.yamlPlainString

object PostKeys {
    val TITLE = listOf("title")
    val DATE = listOf("date", "publishDate", "pubDate", "publish_date")
    val TAGS = listOf("tags", "taxonomies.tags")
    val LANGUAGE = listOf("language", "lang", "locale")
}

object SiteLearn {
    private const val SAMPLE_SIZE = 20
    private const val BUNDLE_NAME = "{slug}/index.md"
    private const val DATED_NAME = "{yyyy}-{mm}-{dd}-{slug}.md"
    private val datedPrefix = Regex("""^\d{4}-\d{2}-\d{2}-""")
    private val identifiers = setOf("id", "uuid", "guid", "slug", "url", "uri", "permalink", "canonical", "aliases", "source")
    private val identifierSuffix = Regex("[_-](?:id|url|uri)$", RegexOption.IGNORE_CASE)
    private val camelIdentifierSuffix = Regex("[a-z](?:Id|ID|Url|URL|Uri|URI)$")
    private val draftRule = DraftRule("draft", "true", "false")
    private val publishedRule = DraftRule("published", "false", "true")
    private val tomlBareDateFormats = setOf("date", "iso-z", "iso-millis-z", "iso-offset")
    private val newestFirst = compareByDescending<ReadPost> { it.date }.thenBy { it.path }
    private val markdown = Parser.builder().build()
    private val urlScheme = Regex("""^[A-Za-z][A-Za-z0-9+.-]*:""")
    private val shardName = Regex("""[0-9A-Fa-f]{64}\.[^.]+""")

    fun learn(preset: Preset, entries: List<TreeEntry>, read: (String) -> ByteArray?): SiteProfile {
        val candidates = candidateFiles(preset, entries)
        val samples = samplePosts(preset, candidates, read)
        val folders = candidates.mapValues { (path, files) -> learnFolder(preset, path, files, samples.getValue(path)) }
        return profile(preset, folders, candidates.mapValues { it.value.size }, samples, entries)
    }

    /**
     * Upgrade a profile saved when the most common date format won, even over posts with a time.
     * [dates] pairs each post's path with its first date as written, newest first. Like [learn], read only the newest.
     */
    fun withPostTimes(profile: SiteProfile, dates: List<Pair<String, String>>): SiteProfile {
        val listed = profile.folders.filter { it.listed }.map { it.path }
        val byFolder = dates.groupBy({ PostFiles.owner(it.first, listed) }, { it.second })
        return profile.copy(folders = profile.folders.map { folder ->
            val dated = folder.template.firstOrNull { it.kind == "date" }
            folder.copy(template = folder.template.map { field ->
                if (field !== dated || PostDate.hasTime(field.style.substringAfter(' '))) return@map field
                val timed = majority(byFolder[folder.path].orEmpty().take(SAMPLE_SIZE)
                    .mapNotNull { PostDate.parse(it)?.format }.filter(PostDate::hasTime)) ?: return@map field
                val (quote, dayOnly) = field.style.split(' ')
                // An English date is text even without quotes, and TOML has no bare form for every format. Keep it text.
                val text = dayOnly != "date" || folder.format == "toml" && timed !in tomlBareDateFormats
                field.copy(style = (if (quote == "plain" && text) "double" else quote) + " " + timed)
            })
        })
    }

    private data class ReadPost(val path: String, val date: Instant?, val header: FrontMatter?, val body: String?)
    private class Sample {
        val newest = TreeSet(newestFirst)
        var anyFrontMatter = false
            private set

        fun consider(post: ReadPost) {
            if (post.header != null) anyFrontMatter = true
            newest.add(post)
            if (newest.size > SAMPLE_SIZE) newest.pollLast()
        }
    }
    private data class Language(val key: String?, val values: List<String>, val asTag: Boolean)
    private data class Literal(val value: String, val style: String)

    private fun learnFolder(preset: Preset, path: String, files: List<TreeEntry>, sample: Sample): Folder {
        val detected = detectFolder(preset, path, files, sample)
        val format = learnFormat(preset, if (detected) sample.newest else emptyList())
        val compatible = sample.newest.mapNotNull { it.header }.filter { it.format.name.lowercase() == format }
        val teaching = if (detected) compatible else emptyList()
        val template = learnTemplate(preset, teaching)
        val language = learnLanguage(preset, template, teaching)
        val fileName = if (detected && sample.newest.isEmpty()) preset.fileName else learnFileName(preset, files)
        return Folder(
            path = path,
            listed = detected,
            format = format,
            template = template,
            fileName = fileName,
            bundle = fileName == BUNDLE_NAME,
            titleLimit = learnTitleLimit(teaching),
            draft = learnDraft(preset, compatible),
            languageKey = language.key,
            languages = language.values,
            languageAsTag = language.asTag,
            detected = detected,
            draftSwitch = false,
        )
    }

    // 1. Expand folder patterns over Git paths, not host filesystem paths.
    private fun candidateFiles(preset: Preset, entries: List<TreeEntry>): Map<String, List<TreeEntry>> {
        val allFolders = "**" in preset.postFolders
        val globs = preset.postFolders.filter { it != "**" && '*' in it }.map { pattern ->
            Regex(pattern.split('*').joinToString("[^/]*") { Regex.escape(it) })
        }
        fun matches(path: String) = allFolders || path in preset.postFolders || globs.any { it.matches(path) }

        // A post can belong only to its directory and, for a bundle index, its parent.
        // PostFiles.of remains the authority for modes, paths, duplicates and ordering.
        val byFolder = mutableMapOf<String, MutableList<TreeEntry>>()
        for (entry in entries) {
            val directory = entry.path.substringBeforeLast('/', "")
            byFolder.getOrPut(directory) { mutableListOf() }.add(entry)
            if (directory.isNotEmpty()) {
                val parent = directory.substringBeforeLast('/', "")
                byFolder.getOrPut(parent) { mutableListOf() }.add(entry)
            }
        }
        return byFolder.filterKeys(::matches).mapValues { (folder, files) -> PostFiles.of(files, folder) }
            .filterValues { it.isNotEmpty() }.toSortedMap()
    }

    // 2. Prefer dates from the first present key. A Jekyll filename only supplies a sort date.
    private fun readPost(preset: Preset, path: String, read: (String) -> ByteArray?): ReadPost? {
        val bytes = try {
            read(path)
        } catch (_: GitError.NotLocal) {
            null
        } ?: return null
        val text = FrontMatter.decode(bytes)
        val parsed = text?.let(FrontMatter::parse)
        val header = parsed?.frontMatter
        val key = header?.valueKeys?.let { keys -> PostKeys.DATE.firstOrNull { it in keys } }
        val date = key?.let { header.scalar(it)?.let(PostDate::parse)?.instant }
            ?: if (preset.generator == "jekyll") {
                datedPrefix.find(path.substringAfterLast('/'))?.let { PostDate.parse(it.value.dropLast(1))?.instant }
            } else null
        // Headerless Markdown has a body, but do not mine possible metadata from a failed parse.
        val body = parsed?.body ?: text?.takeUnless {
            val firstLine = it.removePrefix("\uFEFF").lineSequence().first()
            firstLine == "---" || firstLine == "+++"
        }
        return ReadPost(path, date, header, body)
    }

    private fun samplePosts(
        preset: Preset,
        candidates: Map<String, List<TreeEntry>>,
        read: (String) -> ByteArray?,
    ): Map<String, Sample> {
        val samples = candidates.mapValues { Sample() }
        val memberships = mutableMapOf<String, MutableList<Sample>>()
        for ((folder, files) in candidates) {
            val sample = samples.getValue(folder)
            for (file in files) memberships.getOrPut(file.path) { mutableListOf() }.add(sample)
        }
        // An overlapping bundle contributes to both folders from a single read.
        // Eviction releases its body as soon as no folder needs it.
        for ((path, members) in memberships) {
            val post = readPost(preset, path, read) ?: continue
            for (sample in members) sample.consider(post)
        }
        return samples
    }

    // 3. Files without a readable header still count in the denominator if their bytes were read.
    private fun detectFolder(preset: Preset, path: String, files: List<TreeEntry>, sample: Sample): Boolean =
        if (preset.generator == "plain") sample.anyFrontMatter
        else atLeastHalf(sample.newest.count { it.date != null }, sample.newest.size) ||
            (files.isNotEmpty() && path in preset.postFolders && '*' !in path &&
                (sample.anyFrontMatter || sample.newest.isEmpty()))

    // 4. Discover order before dropping any keys. Each key's voters are already in recency order.
    private fun learnTemplate(preset: Preset, headers: List<FrontMatter>): List<Field> {
        if (headers.isEmpty()) return preset.template
        val order = mutableListOf<String>()
        val sources = mutableMapOf<String, MutableList<FrontMatter>>()
        for (header in headers) {
            var previous: String? = null
            for (key in header.valueKeys) {
                sources.getOrPut(key) {
                    order.add(previous?.let { order.indexOf(it) + 1 } ?: 0, key)
                    mutableListOf()
                }.add(header)
                previous = key
            }
        }
        return order.mapNotNull { key ->
            if (preset.draftNative && key in listOf("draft", "published") && key != preset.draft.key) return@mapNotNull null
            val voters = sources.getValue(key)
            val kind = fieldKind(preset, key, voters)
            if (kind == null) constantField(key, voters, headers.size)
            else if (atLeastHalf(voters.size, headers.size))
                knownField(preset, key, kind, if (kind == "date") timedFirst(key, voters) else voters)
            else null
        }
    }

    private fun fieldKind(preset: Preset, key: String, voters: List<FrontMatter>): String? = when {
        preset.draftNative && key == preset.draft.key -> "draft"
        key in PostKeys.TITLE -> "title"
        key in listOf("description", "summary", "excerpt") -> "description"
        key in PostKeys.DATE -> "date"
        key == "tags" || key == preset.tagsKey -> "tags"
        key in PostKeys.LANGUAGE -> "language"
        key == "draft" || (key == "published" && voters.all {
            val value = it.scalar(key)
            val style = it.style(key)
            draftRule.hides(value, style) || publishedRule.hides(value, style)
        }) -> "draft"
        else -> null
    }

    internal fun isIdentifier(key: String) = key.lowercase() in identifiers ||
        identifierSuffix.containsMatchIn(key) || camelIdentifierSuffix.containsMatchIn(key)

    private fun constantField(key: String, voters: List<FrontMatter>, sampleSize: Int): Field? {
        if (sampleSize < 3 || voters.size != sampleSize || isIdentifier(key)) return null
        val first = voters.first().literal(key) ?: return null
        return if (voters.all { it.literal(key) == first }) Field(key, "constant", first.style, first.value) else null
    }

    /** One post with a time shows that the site accepts it. Follow those posts, so several on one day keep their order. */
    private fun timedFirst(key: String, voters: List<FrontMatter>): List<FrontMatter> = voters.filter { header ->
        header.scalar(key)?.let(PostDate::parse)?.let { PostDate.hasTime(it.format) } == true
    }.ifEmpty { voters }

    private fun knownField(preset: Preset, key: String, kind: String, voters: List<FrontMatter>): Field {
        val fallback = preset.template.firstOrNull { it.key == key && it.kind == kind }
            ?: preset.template.firstOrNull { it.kind == kind }
        if (kind == "tags") {
            val style = majority(voters.mapNotNull { if (it.list(key) != null) it.style(key) else null })
            return Field(key, kind, style ?: fallback?.style ?: "inline plain")
        }
        if (kind == "draft") {
            val literals = voters.mapNotNull { it.literal(key) }
            val yaml = voters.first().format == FrontMatter.Format.YAML
            // A plain YAML word and its quoted spelling can represent the same string.
            val (value, typed) = majority(literals.map {
                it.value to (it.style == "plain" && (!yaml || !yamlPlainString(it.value)))
            }) ?: return Field(key, kind, fallback?.style ?: "plain")
            if (typed) return Field(key, kind, "plain", value)
            val styles = literals.map { it.style }.filter { it != "plain" || (yaml && yamlPlainSafe(value)) }
            return Field(key, kind, majority(styles) ?: "double", value)
        }
        val style = majority(voters.mapNotNull { quote(it.style(key)) }) ?: fallback?.style?.substringBefore(' ') ?: "plain"
        if (kind != "date") return Field(key, kind, style)
        val dates = voters.mapNotNull { header ->
            header.scalar(key)?.let(PostDate::parse)?.let { it.format to quote(header.style(key)) }
        }
        val format = majority(dates.map { it.first })
            ?: fallback?.style?.substringAfter(' ', "iso-offset") ?: "iso-offset"
        val dateStyle = if (voters.first().format == FrontMatter.Format.TOML && format !in tomlBareDateFormats) {
            // English and Jekyll dates are TOML strings. Keep the winning format and its observed quote style.
            majority(dates.filter { it.first == format }.mapNotNull { it.second }.filter { it != "plain" }) ?: "double"
        } else style
        return Field(key, kind, "$dateStyle $format")
    }

    private fun FrontMatter.literal(key: String): Literal? {
        val value = scalar(key) ?: return null
        val style = quote(style(key)) ?: return null
        return Literal(value, style)
    }

    private fun quote(style: String?): String? = when (style) {
        "block" -> "single"
        "plain", "single", "double" -> style
        else -> null
    }

    // 5. Draft visibility is independent of whether the folder or the template was detected.
    private fun learnDraft(preset: Preset, headers: List<FrontMatter>): DraftRule? =
        if (preset.draftNative) preset.draft else listOf(draftRule, publishedRule).firstOrNull { rule ->
            headers.any { rule.hides(it.scalar(rule.key), it.style(rule.key)) }
        }

    // 6. Only posts with a value for the template's language key vote on language-as-tag.
    private fun learnLanguage(preset: Preset, template: List<Field>, headers: List<FrontMatter>): Language {
        val key = template.firstOrNull { it.kind == "language" }?.key ?: return Language(null, emptyList(), false)
        val tagKeys = listOfNotNull("tags", preset.tagsKey).distinct()
        val uses = headers.mapNotNull { header -> header.scalar(key)?.let { it to header } }
        val values = uses.groupBy { it.first }.entries.sortedByDescending { it.value.size }.map { it.key }
        val tagged = uses.count { (language, header) ->
            tagKeys.any { key -> header.list(key).orEmpty().any { it.equals(language, ignoreCase = true) } }
        }
        return Language(key, values, atLeastHalf(tagged, uses.size))
    }

    // 7. A longer uncut title disproves the apparent limit.
    private fun learnTitleLimit(headers: List<FrontMatter>): Int? {
        val titles = headers.flatMap { header -> PostKeys.TITLE.mapNotNull(header::scalar) }
        val longest = titles.maxOfOrNull { it.length } ?: return null
        return longest.takeIf { it >= 20 && titles.any { title -> title.length == it && title.endsWith("...") } }
    }

    // 8. Filename conventions use all tree files; format uses readable headers in the sample.
    private fun learnFileName(preset: Preset, files: List<TreeEntry>): String {
        val names = files.map { it.path.substringAfterLast('/') }
        return when {
            atLeastHalf(names.count { it == "index.md" || it == "index.mdx" }, names.size) -> BUNDLE_NAME
            atLeastHalf(names.count { datedPrefix.containsMatchIn(it) }, names.size) -> DATED_NAME
            else -> preset.fileName
        }
    }

    private fun learnFormat(preset: Preset, sample: Collection<ReadPost>): String =
        if (preset.format != "learned") preset.format else majority(sample.mapNotNull { it.header?.format })?.name?.lowercase() ?: "yaml"

    // 9. The already sorted candidates break ties in file counts by path.
    private fun profile(
        preset: Preset,
        candidates: Map<String, Folder>,
        counts: Map<String, Int>,
        samples: Map<String, Sample>,
        entries: List<TreeEntry>,
    ): SiteProfile {
        val detected = candidates.values.filter { it.detected }
        val defaultFolder = preset.preferredFolders.firstOrNull { candidates[it]?.detected == true }
            ?: detected.maxByOrNull { counts.getValue(it.path) }?.path
            ?: preset.preferredFolders.firstOrNull() ?: "posts"
        val fallback = candidates[defaultFolder] ?: learnFolder(preset, defaultFolder, emptyList(), Sample())
        val listed = if (fallback.detected) fallback else fallback.copy(
            listed = true, fileName = preset.fileName, bundle = preset.fileName == BUNDLE_NAME,
        )
        val folders = (candidates + (defaultFolder to listed)).toSortedMap().values.toList()
        val media = learnMedia(preset, listed.bundle, detected.flatMap { samples.getValue(it.path).newest }, entries)
        return SiteProfile(preset.generator, folders, defaultFolder, media, siteUrl = null, permalink = preset.permalink)
    }

    // 10. Resolve inline image destinations against the tree, not the read callback.
    private fun learnMedia(preset: Preset, bundle: Boolean, sample: List<ReadPost>, entries: List<TreeEntry>): MediaRule {
        val besidePost = MediaRule("", "", "beside-post")
        val paths = entries.mapTo(HashSet()) { it.path }
        // A post in overlapping folder samples votes only once per reference. For ties, the
        // first vote comes from the newest post, then path order and body order.
        val evidence = sample.distinctBy { it.path }.sortedWith(newestFirst).flatMap { post ->
            val directory = post.path.substringBeforeLast('/', "")
            imageDestinations(post.body.orEmpty()).mapNotNull { url ->
                if (url.startsWith("//") || urlScheme.containsMatchIn(url) || url.any { it in "?#\\" }) {
                    return@mapNotNull null
                }
                if (!url.startsWith('/')) {
                    val name = url.removePrefix("./")
                    return@mapNotNull besidePost.takeIf { '/' !in name && PostFiles.join(directory, name) in paths }
                }
                val relative = url.substring(1)
                val path = listOf("public/$relative", "static/$relative", relative).filter { it in paths }.singleOrNull()
                    ?: return@mapNotNull null
                val parts = path.split('/')
                val name = parts.last()
                val directories = parts.dropLast(1)
                val sharded = shardName.matches(name) && directories.takeLast(3) == name.take(6).chunked(2)
                val folder = (if (sharded) directories.dropLast(3) else directories).joinToString("/")
                if (folder.isEmpty() || folder == "public" || folder == "static") return@mapNotNull null
                MediaRule(folder, mediaUrlPrefix(folder), if (sharded) "sha256-sharded" else "slug-n").takeIf { it.valid() }
            }
        }
        return majority(evidence) ?: if (bundle && preset.bundleMedia) besidePost else preset.media ?: MediaRule("", "", "slug-n")
    }

    private fun imageDestinations(body: String): List<String> = buildList {
        markdown.parse(body).accept(object : AbstractVisitor() {
            override fun visit(image: Image) {
                add(image.destination)
            }
        })
    }

    private fun atLeastHalf(count: Int, total: Int): Boolean = total > 0 && count >= total - count

    private fun <T> majority(values: List<T>): T? {
        val counts = values.groupingBy { it }.eachCount()
        return values.maxByOrNull { counts.getValue(it) }
    }
}
