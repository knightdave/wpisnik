package pl.rycerz.wpisnik.core.site

import kotlinx.serialization.Serializable

@Serializable
data class SiteProfile(
    val generator: String,
    val folders: List<Folder>,
    val defaultFolder: String,
    val media: MediaRule,
    val siteUrl: String?,
    val permalink: String?,
)

@Serializable
data class Folder(
    val path: String,
    val listed: Boolean,
    val format: String,
    val template: List<Field>,
    val fileName: String,
    val bundle: Boolean,
    val titleLimit: Int?,
    val draft: DraftRule?,
    val languageKey: String?,
    val languages: List<String>,
    val languageAsTag: Boolean,
    val detected: Boolean = false,
    val draftSwitch: Boolean = false,
    val permalink: String? = null,  // null inherits the site pattern, an empty string disables public links
)

@Serializable
data class Field(val key: String, val kind: String, val style: String, val value: String? = null)

@Serializable
data class DraftRule(val key: String, val hiddenValue: String, val visibleValue: String)

@Serializable
data class MediaRule(val folder: String, val urlPrefix: String, val naming: String)

fun SiteProfile.folder(path: String): Folder = folders.first { it.path == path }

fun mediaUrlPrefix(folder: String): String = "/" + when {
    folder.startsWith("public/") -> folder.removePrefix("public/")
    folder.startsWith("static/") -> folder.removePrefix("static/")
    else -> folder
}

fun MediaRule.valid(): Boolean = when (naming) {
    "beside-post" -> folder.isEmpty() && urlPrefix.isEmpty()
    "sha256-sharded", "slug-n" -> folder.isNormalizedRelativeDirectory() &&
        (urlPrefix == "/" || urlPrefix.startsWith('/') &&
            urlPrefix.substring(1).isNormalizedRelativeDirectory() &&
            urlPrefix.none { it.isWhitespace() || it == '?' || it == '#' })
    else -> false
}

private fun String.isNormalizedRelativeDirectory(): Boolean =
    none { it == '\\' || it.isISOControl() } && split('/').all { segment ->
        segment.isNotEmpty() && segment != "." && segment != ".." && !segment.equals(".git", ignoreCase = true)
    }

fun DraftRule.hides(value: String?, style: String?): Boolean = style == "plain" &&
    (value == hiddenValue || value == hiddenValue.replaceFirstChar { it.titlecase() } || value == hiddenValue.uppercase())
