package pl.rycerz.wpisnik.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.AppContainer
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.CopyContent
import pl.rycerz.wpisnik.outbox.SavedPost
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.settings.CopyPage
import pl.rycerz.wpisnik.ui.settings.addressLines
import pl.rycerz.wpisnik.ui.settings.currentSite
import pl.rycerz.wpisnik.ui.settings.whenSaved
import pl.rycerz.wpisnik.ui.theme.PostType

internal data class RescueQuestion(
    val content: CopyContent,
    val site: Site? = null,
    val folders: List<String> = emptyList(),
    val selected: String? = null,
)

private class ReadCopy(private val app: AppContainer, val id: String) : ViewModel() {
    var content by mutableStateOf<CopyContent?>(null)
    var question by mutableStateOf<RescueQuestion?>(null)
    var failure by mutableStateOf<Int?>(null)
    var busy by mutableStateOf(false)
    var created by mutableStateOf<String?>(null)

    init {
        viewModelScope.launch {
            app.outbox.posts.map { it[id] }.distinctUntilChanged().collectLatest { post ->
                question = null
                failure = null
                content = null
                if (post != null) content = withContext(Dispatchers.IO) { app.savedCopies.read(post) }
            }
        }
    }

    private fun current(shown: CopyContent) = app.outbox.posts.value[id] == shown.post && content === shown

    fun ask(shown: CopyContent) {
        if (busy || !current(shown) || question != null) return
        failure = null
        val post = shown.post
        if (post.savedAt == null) {
            if (post.canKeep) question = RescueQuestion(shown)
            return
        }
        busy = true
        viewModelScope.launch {
            val (site, folders) = withContext(Dispatchers.IO) {
                val site = app.siteStore.load()
                site to site?.profile?.folders.orEmpty().map { it.path }.filter { path ->
                    site != null && app.outboxActions.canDraftIn(site, path, shown.photos.any { it.include })
                }
            }
            busy = false
            if (!current(shown)) return@launch
            when {
                site == null -> failure = R.string.copy_no_site
                folders.isEmpty() -> failure = R.string.copy_bad_folder
                else -> {
                    val original = post.draft.folder.takeIf {
                        it in folders && post.destination.address == site.repository &&
                            post.destination.branch == (site.branch ?: site.resolvedBranch)
                    }
                    question = RescueQuestion(shown, site, folders, original)
                }
            }
        }
    }

    fun confirm(shown: RescueQuestion) {
        if (busy || question !== shown || !current(shown.content)) return
        question = null
        busy = true
        viewModelScope.launch {
            val failed = if (shown.site == null) {
                val kept = withContext(Dispatchers.IO) { app.savedCopies.keep(shown.content) }
                if (kept) null else R.string.copy_failed
            } else {
                created = withContext(Dispatchers.IO) {
                    app.savedCopies.start(shown.content, shown.site, requireNotNull(shown.selected))
                }
                if (created != null) null else R.string.copy_draft_failed
            }
            if (failed != null && current(shown.content)) {
                val refreshed = withContext(Dispatchers.IO) { app.savedCopies.read(shown.content.post) }
                if (current(shown.content)) {
                    failure = failed
                    content = refreshed
                }
            }
            busy = false
        }
    }
}

@Composable
internal fun PostCopyRoute(app: AppContainer, id: String, back: () -> Unit, finished: () -> Unit, edit: (String) -> Unit) {
    val model = viewModel { ReadCopy(app, id) }
    val posts by app.outbox.posts.collectAsState()
    val post = posts[id]
    val created = model.created
    LaunchedEffect(post, created) {
        if (created != null) {
            model.created = null
            edit(created)
        } else if (post == null) finished()
    }
    if (post == null) return
    BackHandler(enabled = model.busy) {}
    val online by androidx.compose.runtime.produceState(true, app, post.waiting) {
        if (post.waiting) withContext(Dispatchers.IO) { app.online.collect { value = it } }
    }
    PostCopyScreen(post, model.content?.takeIf { it.post == post }, online, model.busy, model.failure,
        site = app.currentSite(), onBack = { if (!model.busy) back() }, onAsk = model::ask)
    model.question?.takeIf { it.content.post == post }?.let { shown ->
        RescueDialog(shown, { model.question = null }, { model.question = shown.copy(selected = it) }) { model.confirm(shown) }
    }
}

@Composable
internal fun PostCopyScreen(
    post: SavedPost, content: CopyContent?, online: Boolean, busy: Boolean, failure: Int?,
    onBack: () -> Unit, site: Site? = null, onAsk: (CopyContent) -> Unit,
) {
    val saved = post.savedAt != null
    val colors = MaterialTheme.colorScheme
    CopyPage(if (saved) R.string.copy_saved else R.string.copy_title, onBack) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            .verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val status = when {
                saved -> post.whenSaved()
                post.sending -> stringResource(R.string.copy_busy)
                post.waiting -> stringResource(if (online) R.string.copy_online else R.string.copy_offline)
                else -> stringResource(if (post.deleting) R.string.pair_delete_stopped else R.string.copy_stopped)
            }
            Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.labelLarge)
            Text(stringResource(when {
                saved && post.deleting -> R.string.copy_delete_help
                saved -> R.string.copy_archive_help
                post.deleting -> R.string.pair_delete_warning
                else -> R.string.pair_warning
            }))
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text((listOf(post.addressLines(site)) + post.roots).joinToString("\n"), style = PostType.codeSmall)
                    Text(post.draft.title?.takeIf { it.isNotBlank() } ?: post.title,
                        Modifier.semantics { heading() }, style = PostType.title)
                    post.draft.description?.takeIf { it.isNotBlank() }?.let {
                        Text(it, color = colors.onSurfaceVariant)
                    }
                    Text(post.draft.text)
                    if (content != null) {
                        if (content.missingBase) Text(stringResource(R.string.copy_missing_source), color = colors.error)
                        for (available in listOf(true, false)) {
                            val group = content.photos.filter { it.available == available }
                            if (group.isEmpty()) continue
                            Text(stringResource(if (available) R.string.copy_available else R.string.copy_missing),
                                Modifier.semantics { heading() }, style = MaterialTheme.typography.labelLarge)
                            for (photo in group) {
                                Text(photo.path, style = PostType.codeSmall)
                                if (photo.description.isNotBlank()) Text(photo.description)
                            }
                        }
                    }
                }
            }
            if (post.waiting) Text(stringResource(if (online) R.string.pair_pending else R.string.pair_offline))
            if (failure != null) Text(stringResource(failure), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = colors.error)
            when {
                post.sending -> Text(stringResource(R.string.copy_working))
                content == null -> Text(stringResource(R.string.copy_loading))
                else -> Button(onClick = { onAsk(content) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(if (saved) R.string.copy_start else R.string.copy_keep))
                }
            }
        }
    }
}

@Composable
internal fun RescueDialog(question: RescueQuestion, dismiss: () -> Unit, select: (String) -> Unit, confirm: () -> Unit) {
    val post = question.content.post
    val start = post.savedAt != null
    val title = stringResource(when {
        start -> R.string.copy_start_ask
        post.deleting -> R.string.copy_delete_ask
        else -> R.string.copy_stop_ask
    })
    WpisnikDialog(dismiss) {
        Text(title, Modifier.semantics { paneTitle = title; heading() }, style = MaterialTheme.typography.headlineSmall)
        if (start) {
            Text(stringResource(R.string.copy_start_help))
            val photos = question.content.photos
            if (photos.any { it.inline && it.include }) Text(stringResource(R.string.copy_inline))
            for (missing in listOf(true, false)) {
                val left = photos.filter { !it.include && it.available != missing }
                if (left.isEmpty()) continue
                Text(stringResource(if (missing) R.string.copy_missing else R.string.copy_too_many))
                Text(left.joinToString("\n") { it.path }, style = PostType.codeSmall)
            }
            Text(stringResource(R.string.copy_folder))
            Column(Modifier.selectableGroup()) {
                for (path in question.folders) {
                    val chosen = path == question.selected
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(chosen, role = Role.RadioButton, onClick = { select(path) }),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = chosen, onClick = null)
                        Text(path.ifBlank { "/" }, Modifier.padding(start = 12.dp), style = PostType.codeSmall)
                    }
                }
            }
        } else {
            Text(stringResource(if (post.deleting) R.string.copy_delete_warning else R.string.copy_stop_warning))
            Text(stringResource(R.string.copy_location))
            Text(post.path, style = PostType.codeSmall)
            Text(stringResource(R.string.copy_reserves))
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            DialogButton(R.string.setup_cancel, dismiss)
            DialogButton(if (start) R.string.copy_draft else R.string.copy_stop, confirm,
                enabled = !start || question.selected != null)
        }
    }
}
