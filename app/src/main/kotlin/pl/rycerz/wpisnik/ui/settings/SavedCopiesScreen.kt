package pl.rycerz.wpisnik.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.AppContainer
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.addressOf
import pl.rycerz.wpisnik.outbox.SavedPost
import pl.rycerz.wpisnik.ui.parts.BarTitle
import pl.rycerz.wpisnik.ui.parts.GroupRule
import pl.rycerz.wpisnik.ui.theme.AppBarHeight
import pl.rycerz.wpisnik.ui.theme.PostType

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CopyPage(@StringRes title: Int, back: () -> Unit, content: @Composable (PaddingValues) -> Unit) {
    val background = MaterialTheme.colorScheme.background
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = background,
        topBar = {
            TopAppBar(
                title = { BarTitle(stringResource(title)) },
                navigationIcon = {
                    IconButton(onClick = back, modifier = Modifier.size(48.dp)) {
                        Icon(BackIcon, stringResource(R.string.setup_back))
                    }
                },
                expandedHeight = AppBarHeight,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = background),
            )
        },
        content = content,
    )
}

/** Null until it is read, and when there is none. */
@Composable
internal fun AppContainer.currentSite(): Site? = produceState<Site?>(null, this) {
    value = withContext(Dispatchers.IO) { siteStore.load() }
}.value

internal fun SavedPost.addressLines(site: Site?) = buildList {
    RemoteAddress.parse(site.addressOf(destination.address))?.let { add(if (savedAt == null) it.host else it.url) }
    add(destination.branch)
    add(path)
    editing?.original?.path?.takeIf { it != path }?.let(::add)
}.joinToString("\n")

@Composable
internal fun SavedPost.whenSaved(): String {
    val format = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withLocale(LocalConfiguration.current.locales[0]).withZone(ZoneId.systemDefault())
    return stringResource(if (deleting) R.string.copy_saved_deletion else R.string.copy_saved_update,
        format.format(Instant.ofEpochMilli(requireNotNull(savedAt))))
}

@Composable
internal fun SavedCopiesScreen(posts: List<SavedPost>, site: Site?, onBack: () -> Unit, onRead: (String) -> Unit) {
    CopyPage(R.string.copies_title, onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            item {
                Text(stringResource(R.string.copies_help), Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(posts.sortedByDescending { it.savedAt }, key = { it.id }) { post ->
                GroupRule()
                Column(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable(role = Role.Button) { onRead(post.id) }.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(post.title, style = PostType.title)
                    Text(post.addressLines(site), style = PostType.codeSmall)
                    Text(post.whenSaved(), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
