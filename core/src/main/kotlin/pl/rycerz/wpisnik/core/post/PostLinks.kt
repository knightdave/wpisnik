package pl.rycerz.wpisnik.core.post

import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlinx.serialization.Serializable
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.core.site.SiteProfile

/** Raw date preserves the author's calendar day. A malformed override must never fall back to a guess. */
@Serializable
data class PostLinkFacts(
    val date: String? = null,
    val slug: String? = null,
    val overridePath: String? = null,
    val unsupported: Boolean = false,
    val categorized: Boolean = false,
)

/** Only literal path segments and {slug}, {year}, {month}, {day}. No external lookup or URI resolution. */
object PostLinks {
    private val dated = Regex("""(\d{4}-\d{2}-\d{2})-(.+)""")
    private val token = Regex("""\{(slug|year|month|day|yyyy|mm|dd)\}""")
    private val simpleSlug = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    private val encodedSeparator = Regex("%2[fF]|%5[cC]")

    fun validSite(address: String) = base(address) != null

    fun validPattern(pattern: String): Boolean =
        "{slug}" in pattern && pattern.length <= 2048 && path(token.replace(pattern, "x")) != null

    fun address(profile: SiteProfile, file: String, facts: PostLinkFacts, draft: Boolean): String? {
        if (draft || facts.unsupported) return null
        val base = base(profile.siteUrl ?: return null) ?: return null
        val listed = profile.folders.filter { it.listed }
        val owner = PostFiles.owner(file, listed.map { it.path }) ?: return null
        val folder = listed.singleOrNull { it.path == owner } ?: return null
        if (folder.permalink == "") return null
        facts.overridePath?.let { return base + (path(it) ?: return null) }
        val pattern = folder.permalink ?: profile.permalink ?: return null
        if (!validPattern(pattern)) return null

        val relative = file.removePrefix(PostFiles.prefix(owner))
        val stem = if ('/' in relative) relative.substringBefore('/') else relative.substringBeforeLast('.')
        val datedRule = folder.fileName.substringBeforeLast('.') == "{yyyy}-{mm}-{dd}-{slug}"
        val parts = if (datedRule) dated.matchEntire(stem) else null
        if (datedRule && parts == null && facts.slug == null) return null
        val slug = facts.slug ?: parts?.groupValues?.get(2) ?: stem
        // Generator-specific slug conversion is outside the pattern. Accept literal
        // lower-case names only. A complete explicit URL above needs no slug at all.
        if (!segment(slug) || slug.any { !it.isLowerCase() && !it.isDigit() && it !in "-_." }) return null
        // A preset cannot predict transliteration, category directories or a custom
        // collection id. An explicit site-relative override above has its own path.
        when (profile.generator) {
            "zola" -> if (!simpleSlug.matches(slug) || facts.slug == null && dated.matches(slug)) return null
            "astro" -> if (stem.startsWith('_') || facts.slug == null && '.' in stem) return null
            "jekyll" -> if (datedRule && parts == null || facts.categorized && folder.permalink == null) return null
        }
        val sourceDay = facts.date?.let(PostDate::localDate)
        val day = if (parts == null) sourceDay else try {
            LocalDate.parse(parts.groupValues[1])
        } catch (_: DateTimeParseException) {
            return null
        }
        if (token.findAll(pattern).any { it.groupValues[1] != "slug" }) {
            if (day == null || day.year !in 1..9999) return null
            if (facts.date != null && day != sourceDay) return null
        }
        val expanded = token.replace(pattern) {
            when (it.groupValues[1]) {
                "slug" -> encode(slug)
                "year", "yyyy" -> day!!.year.toString().padStart(4, '0')
                "month", "mm" -> day!!.monthValue.toString().padStart(2, '0')
                else -> day!!.dayOfMonth.toString().padStart(2, '0')
            }
        }
        return base + (path(expanded) ?: return null)
    }

    private fun base(value: String): String? {
        if (value.length > 2048 || !value.hasPairedSurrogates()) return null
        val uri = parse(value) ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrEmpty() ||
            uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            uri.rawAuthority.endsWith(':') || uri.port != -1 && uri.port !in 1..65535) return null
        val prefix = if (uri.rawPath.isEmpty()) "" else (path(uri.rawPath) ?: return null).removeSuffix("/")
        return uri.scheme.lowercase() + "://" + uri.rawAuthority + prefix
    }

    /** Decode once and validate at a segment boundary. Do not let encoded slashes create new segments. */
    private fun path(raw: String): String? {
        if (!raw.startsWith('/') || raw.startsWith("//") || raw.length > 4096 ||
            !raw.hasPairedSurrogates() || encodedSeparator.containsMatchIn(raw)) return null
        if (raw == "/") return raw
        val uri = parse(raw) ?: return null
        if (uri.rawPath != raw) return null
        val parts = uri.path.drop(1).removeSuffix("/").split('/')
        if (!parts.all(::segment)) return null
        return parts.joinToString("/", "/", if (raw.endsWith('/')) "/" else "", transform = ::encode)
    }

    private fun segment(value: String) = value.isNotBlank() && value != "." && value != ".." &&
        value.hasPairedSurrogates() && value.none { it.isISOControl() || it in "/\\%:#?{}\uFFFD" }

    private fun encode(segment: String) =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20").replace("*", "%2A")

    private fun parse(value: String): URI? = try { URI(value) } catch (_: URISyntaxException) { null }
}
