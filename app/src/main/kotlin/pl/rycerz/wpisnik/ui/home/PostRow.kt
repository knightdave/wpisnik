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
import pl.rycerz.wpisnik.data.excerpt
import pl.rycerz.wpisnik.data.isNote
import pl.rycerz.wpisnik.data.rowText
import pl.rycerz.wpisnik.ui.composer.PhotoPreview
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons
import pl.rycerz.wpisnik.ui.theme.PostType

@Composable
internal fun PostRow(
    post: PostMeta, date: String?, sent: Boolean, refreshSemantics: Modifier, preview: PhotoPreview,
    onPost: (PostMeta) -> Unit, visit: (() -> Unit)?, working: Boolean,
    owner: String?, multiple: Boolean, compact: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val note = post.downloaded && post.isNote()
    val folder = owner?.substringAfterLast('/')?.ifEmpty { "/" }
    val count = if (post.photos > 0) pluralStringResource(R.plurals.home_photos, post.photos, post.photos) else null
    // Bound the text sent to layout and accessibility while leaving room for six full lines.
    val line = when {
        !post.downloaded -> post.path.substringAfterLast('/')
        compact -> post.rowText()
        else -> post.rowText(noteLimit = 512)
    }
    val title = line.ifBlank { count.orEmpty() }
    val excerpt = post.excerpt().takeIf { post.downloaded && !note && it.isNotBlank() }
    val status = when {
        !post.downloaded -> stringResource(R.string.home_not_downloaded)
        post.draft -> stringResource(R.string.home_site_draft)
        else -> null
    }
    val delivered = if (sent) stringResource(R.string.home_sent) else null
    val language = post.language?.uppercase()
    val spoken = listOfNotNull(title, excerpt, status, delivered, folder, date, language, count?.takeIf { line.isNotBlank() })
        .joinToString(", ")
    val edit = stringResource(R.string.home_edit)
    val open = { onPost(post) }
    val photo = post.thumbnail?.photo()
    val heading = if (note) (if (multiple) folder else date) ?: folder ?: date else title
    val meta = listOfNotNull(
        folder?.takeIf { multiple && (compact || !note) },
        date?.takeUnless { note && !compact && heading == date },
        language,
    )
    val content = Modifier.fillMaxWidth().heightIn(min = 60.dp)
        .testTag("post-row").clickable(enabled = !working, onClickLabel = edit, onClick = open)
        .then(refreshSemantics).clearAndSetSemantics {
            text = AnnotatedString(title)
            contentDescription = spoken
        }.padding(start = 16.dp, end = 16.dp, top = 16.dp)
    Column(Modifier.fillMaxWidth().testTag("site-row")) {
        if (compact) {
            Column(content.padding(bottom = 14.dp)) {
                PostMetaLine(post, status, delivered, meta, Modifier.padding(end = 36.dp).heightIn(min = 20.dp))
                Row(Modifier.fillMaxWidth().padding(top = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(title, style = when {
                            !post.downloaded -> PostType.code
                            note -> PostType.note
                            else -> PostType.title.copy(fontSize = 17.sp)
                        }, maxLines = if (note) 3 else 2, overflow = TextOverflow.Ellipsis)
                        if (excerpt != null) Text(excerpt, Modifier.testTag("post-excerpt"),
                            style = PostType.text.copy(fontSize = 15.sp, lineHeight = 22.sp),
                            color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (photo != null) preview(photo, Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)).testTag("home-thumbnail"))
                }
            }
        } else {
            Column(content) {
                Row(Modifier.fillMaxWidth().padding(end = 36.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (photo != null || LocalDensity.current.fontScale <= 1.3f) {
                        val tile = Modifier.size(46.dp).clip(RoundedCornerShape(14.dp))
                        Box(tile) {
                            FolderMark(folder ?: post.path.substringBeforeLast('/', "").substringAfterLast('/').ifEmpty { "/" })
                            if (photo != null) preview(photo, Modifier.size(46.dp).testTag("home-thumbnail"))
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        if (heading != null) Text(heading,
                            style = if (post.downloaded) PostType.title else PostType.code,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        PostMetaLine(post, status, delivered, meta)
                    }
                }
                val body = if (note) title else excerpt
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

private val folderColors = listOf(
    Color(0xffbde9de) to Color(0xff10564f), Color(0xffd5e5ff) to Color(0xff204978),
    Color(0xffe4ddfa) to Color(0xff53438a), Color(0xffffdfc3) to Color(0xff75451f),
)

@Composable
private fun FolderMark(folder: String) {
    val (paper, ink) = folderColors[folder.hashCode().mod(folderColors.size)]
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    Box(
        Modifier.fillMaxSize().background(if (dark) paper.copy(alpha = 0.8f) else paper)
            .drawBehind {
                drawCircle(ink.copy(alpha = 0.12f), size.width * 0.72f, Offset(size.width * 0.18f, size.height * 1.45f))
                drawCircle(ink.copy(alpha = 0.09f), size.width * 0.72f, Offset(size.width, size.height * 1.38f))
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(folder.substring(0, folder.offsetByCodePoints(0, 1)).uppercase(),
            color = ink, fontWeight = FontWeight.Medium, fontSize = 22.sp, maxLines = 1)
    }
}
