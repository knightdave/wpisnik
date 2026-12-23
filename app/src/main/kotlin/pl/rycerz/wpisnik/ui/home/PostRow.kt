package pl.rycerz.wpisnik.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.data.TIMELINE_TEXT_LIMIT
import pl.rycerz.wpisnik.data.afterHeadline
import pl.rycerz.wpisnik.data.excerpt
import pl.rycerz.wpisnik.data.headline
import pl.rycerz.wpisnik.data.isNote
import pl.rycerz.wpisnik.data.rowText
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons
import pl.rycerz.wpisnik.ui.theme.PostType

@Composable
internal fun PostRow(
    post: PostMeta, date: String?, sent: Boolean, refreshSemantics: Modifier, preview: @Composable (PostMeta, Modifier) -> Unit,
    onPost: (PostMeta) -> Unit, visit: (() -> Unit)?, working: Boolean,
    owner: String?, showFolder: Boolean, compact: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val note = post.downloaded && post.isNote()
    val folder = owner?.substringAfterLast('/')?.ifEmpty { "/" }
    val count = if (post.photos > 0) pluralStringResource(R.plurals.home_photos, post.photos, post.photos) else null
    // Bound the text sent to layout and accessibility while leaving room for six full lines.
    val line = when {
        !post.downloaded -> post.path.substringAfterLast('/')
        compact -> post.rowText()
        else -> post.rowText(noteLimit = TIMELINE_TEXT_LIMIT)
    }
    val headline = post.headline().ifBlank { count ?: post.path.substringAfterLast('/') }
    val accessible = line.ifBlank { headline }
    val excerpt = post.excerpt().takeIf { post.downloaded && !note && it.isNotBlank() }
    val body = if (note) line.afterHeadline(headline).takeIf { it.isNotBlank() } else excerpt
    val status = when {
        !post.downloaded -> stringResource(R.string.home_not_downloaded)
        post.draft -> stringResource(R.string.home_site_draft)
        else -> null
    }
    val delivered = if (sent) stringResource(R.string.home_sent) else null
    val language = post.language?.uppercase()
    val spoken = listOfNotNull(accessible, excerpt, status, delivered, folder, date, language, count?.takeIf { line.isNotBlank() })
        .joinToString(", ")
    val edit = stringResource(R.string.home_edit)
    val open = { onPost(post) }
    val hasPhoto = post.thumbnail != null || post.cover != null || post.images.isNotEmpty()
    val visibleFolder = folder.takeIf { showFolder }
    val meta = if (compact) listOfNotNull(visibleFolder, date, language) else listOfNotNull(date, visibleFolder, language)
    val content = Modifier.fillMaxWidth().heightIn(min = 60.dp)
        .testTag("post-row").clickable(enabled = !working, onClickLabel = edit, onClick = open)
        .then(refreshSemantics).clearAndSetSemantics {
            text = AnnotatedString(accessible)
            contentDescription = spoken
        }.padding(start = 16.dp, end = 16.dp, top = 16.dp)
    Column(Modifier.fillMaxWidth().testTag("site-row")) {
        if (compact) {
            Column(content.padding(bottom = 14.dp)) {
                PostMetaLine(post, status, delivered, meta, Modifier.padding(end = 36.dp).heightIn(min = 20.dp))
                Row(Modifier.fillMaxWidth().padding(top = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(headline, style = if (post.downloaded) PostType.title.copy(fontSize = 17.sp) else PostType.code,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (body != null) Text(body, Modifier.testTag("post-excerpt"),
                            style = PostType.text.copy(fontSize = 15.sp, lineHeight = 22.sp),
                            color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (hasPhoto) {
                        Box(Modifier.size(56.dp).clip(RoundedCornerShape(14.dp))) {
                            preview(post, Modifier.fillMaxSize().testTag("home-thumbnail"))
                        }
                    }
                }
            }
        } else {
            Column(content) {
                Row(
                    Modifier.fillMaxWidth().padding(end = 36.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (hasPhoto || LocalDensity.current.fontScale <= 1.3f) {
                        Box(Modifier.size(46.dp).clip(RoundedCornerShape(14.dp))) {
                            HeadlineMark(headline)
                            if (hasPhoto) preview(post, Modifier.fillMaxSize().testTag("home-thumbnail"))
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(headline,
                            style = if (post.downloaded) PostType.title else PostType.code,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        PostMetaLine(post, status, delivered, meta)
                    }
                }
                if (body != null) Text(body, Modifier.padding(top = 9.dp).testTag(if (note) "post-note" else "post-excerpt"),
                    style = PostType.text, maxLines = if (note) 6 else 3, overflow = TextOverflow.Ellipsis)
            }
            FlowRow(
                Modifier.fillMaxWidth().testTag("post-actions").padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(onClick = open, enabled = !working,
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant)) {
                    Icon(WpisnikIcons.Pen, null, Modifier.size(18.dp))
                    Text(edit, Modifier.padding(start = 6.dp), fontWeight = FontWeight.Normal)
                }
                if (visit != null) SiteLink(visit)
            }
        }
    }
}

@Composable
private fun PostMetaLine(
    post: PostMeta, status: String?, sent: String?, meta: List<String>, modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        if (status != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (post.downloaded) WpisnikIcons.Draft else WpisnikIcons.CloudOff,
                null, Modifier.size(17.dp), tint = colors.primary)
            Text(status, Modifier.padding(start = 4.dp), color = colors.primary, style = MaterialTheme.typography.bodyMedium)
        }
        if (sent != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(WpisnikIcons.Check, null, Modifier.testTag("sent-check").size(17.dp), tint = colors.primary)
            Text(sent, Modifier.padding(start = 4.dp), color = colors.primary, style = MaterialTheme.typography.bodyMedium)
        }
        if (meta.isNotEmpty()) Text(meta.joinToString("  ·  "), style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant)
        if (post.photos > 0) Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(WpisnikIcons.Image, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            Text(post.photos.toString(), Modifier.padding(start = 4.dp),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}

private val tileColors = listOf(
    Color(0xffbde9de) to Color(0xff10564f), Color(0xffd5e5ff) to Color(0xff204978),
    Color(0xffe4ddfa) to Color(0xff53438a), Color(0xffffdfc3) to Color(0xff75451f),
)

@Composable
private fun HeadlineMark(headline: String) {
    val (paper, ink) = tileColors[headline.hashCode().mod(tileColors.size)]
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    Box(
        Modifier.fillMaxSize().background(if (dark) paper.copy(alpha = 0.8f) else paper)
            .drawBehind {
                drawCircle(ink.copy(alpha = 0.12f), size.width * 0.72f, Offset(size.width * 0.18f, size.height * 1.45f))
                drawCircle(ink.copy(alpha = 0.09f), size.width * 0.72f, Offset(size.width, size.height * 1.38f))
            },
        contentAlignment = Alignment.Center,
    ) {
        val letter = headline.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar() ?: '·'
        val scale = LocalDensity.current.fontScale
        Text(letter.toString(), color = ink, fontWeight = FontWeight.Medium,
            fontSize = (22f / maxOf(1f, scale / 1.3f)).sp, maxLines = 1)
    }
}
