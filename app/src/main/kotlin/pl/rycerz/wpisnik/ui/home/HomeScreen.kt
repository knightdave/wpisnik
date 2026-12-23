package pl.rycerz.wpisnik.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostDate
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.ui.composer.PhotoPreview
import pl.rycerz.wpisnik.ui.parts.ActionLine
import pl.rycerz.wpisnik.ui.parts.AuthorDialog
import pl.rycerz.wpisnik.ui.parts.EmptyState
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons
import pl.rycerz.wpisnik.ui.theme.AppBarHeight
import pl.rycerz.wpisnik.ui.theme.PostType

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: HomeState,
    onRefresh: () -> Unit,
    onSearch: () -> Unit,
    onCloseSearch: () -> Unit,
    onQuery: (String) -> Unit,
    onSettings: () -> Unit,
    onFix: () -> Unit,
    onNewPost: () -> Unit,
    today: LocalDate,
    onOutboxTap: (OnPhoneRow) -> Unit, // a row whose tap is OpenDraft or Edit was tapped
    onOutboxAction: (OnPhoneRow) -> Unit, // the action on a failed row's state line
    onOutboxEdit: (String) -> Unit, // the menu's Edit, with the row's id
    onOutboxDiscard: (String) -> Unit, // Discard, confirmed in the dialog, with the row's id
    onAuthorSave: (editId: Long, name: String, email: String) -> Unit, // the author dialog's Save
    onAuthorDismiss: (editId: Long) -> Unit, // the author dialog's Cancel, Back or a tap outside
    onUndo: (UndoOffer) -> Unit, // the snackbar's Undo, with the offer it was shown for
    preview: PhotoPreview = { _, _ -> },
    postPreview: @Composable (PostMeta, Modifier, Boolean) -> Unit = { post, modifier, _ ->
        post.thumbnail?.let { preview(it.photo(), modifier) }
    },
    onPost: (PostMeta) -> Unit = {},
    address: (PostMeta) -> String? = { null },
    onVisit: (String) -> Unit = {},
    onDelete: (PostMeta) -> Unit = {},
    onReserved: (PostMeta) -> Boolean = { false },
    onResolve: (OnPhoneRow, Resolution) -> Unit = { _, _ -> },
    listedFolders: List<String> = emptyList(),
    phone: Boolean = false,
    onPhone: (Boolean) -> Unit = {},
    postNotice: @Composable () -> Unit = {},
) = HomeTheme {
    val colors = MaterialTheme.colorScheme
    val keyboard = LocalSoftwareKeyboardController.current
    val closeSearch = {
        keyboard?.hide()
        onCloseSearch()
    }
    BackHandler(enabled = phone && !state.searching) { onPhone(false) }
    BackHandler(enabled = state.searching, onBack = closeSearch)
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val folder = selected?.takeIf { listedFolders.size > 1 && it in listedFolders }
    val posts = remember(state.posts, folder, listedFolders, state.searching) {
        if (state.searching || folder == null) state.posts
        else state.posts.filter { PostFiles.owner(it.path, listedFolders) == folder }
    }

    val locale = LocalConfiguration.current.locales[0]
    val shortDate = remember(locale) { DateTimeFormatter.ofPattern("d MMM", locale) }
    val longDate = remember(locale) { DateTimeFormatter.ofPattern("d MMM yyyy", locale) }
    val refreshLabel = stringResource(R.string.home_refresh_posts)
    val refreshSemantics = Modifier.semantics {
        customActions = listOf(CustomAccessibilityAction(refreshLabel) {
            onRefresh()
            true
        })
    }
    val count = state.outbox.size + state.unreadable
    val failures = remember(state.outbox) { state.outbox.filter { it.reason != null } }
    val warning = !phone && !state.searching && (failures.isNotEmpty() || state.unreadable > 0)
    // Discard asks first. The question names its row by id, so it survives a rotation. It holds only while the row under
    // that id still offers Discard, and goes for good when it does not (a waiting post that started sending) or leaves.
    var discarding by rememberSaveable { mutableStateOf<String?>(null) }
    val asked = discarding?.let { id -> state.outbox.firstOrNull { it.id == id && it.menu != RowMenu.None } }
    LaunchedEffect(asked == null) { if (asked == null) discarding = null }
    var deleting by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var resolving by rememberSaveable { mutableStateOf<List<String>?>(null) }
    val delete = deleting?.let { key -> state.posts.firstOrNull { it.question() == key && it.deleteKey() !in state.working } }
    val conflict = resolving?.let { key -> state.outbox.firstOrNull { it.question() == key && it.id !in state.working } }
    LaunchedEffect(delete == null, deleting) { if (delete == null) deleting = null }
    LaunchedEffect(conflict == null, resolving) { if (conflict == null) resolving = null }
    val homeList = rememberLazyListState()
    val searchList = rememberLazyListState()
    val phoneList = rememberLazyListState()
    val shown = when {
        state.searching -> searchList
        phone -> phoneList
        else -> homeList
    }
    val docked = !state.searching && (LocalDensity.current.fontScale > 1.3f || state.undo != null)
    val showWrite by remember(shown) {
        derivedStateOf { !shown.canScrollBackward || !shown.lastScrolledForward }
    }
    fun showPhone(value: Boolean) {
        if (state.searching) closeSearch()
        if (value) phoneList.requestScrollToItem(0)
        onPhone(value)
    }

    // Follow insertions at the very top without moving readers further down.
    val banner = state.problem != null
    val firstPost = posts.firstOrNull()?.path
    // Compare with the last time the timeline was visible. Search results and the
    // local queue must not overwrite its first post or the presence of a warning.
    val seen = remember { ListStart(banner, warning, firstPost) }
    if (!phone && !state.searching) SideEffect {
        if ((banner && !seen.banner) || (warning && !seen.warning) || firstPost != seen.firstPost) {
            // The restored index and offset are available before the first measurement.
            if (homeList.firstVisibleItemIndex == 0 && homeList.firstVisibleItemScrollOffset == 0 &&
                !homeList.isScrollInProgress) {
                homeList.requestScrollToItem(0)
            }
        }
        seen.banner = banner
        seen.warning = warning
        seen.firstPost = firstPost
    }
    if (state.searching) {
        var shownQuery by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(state.query) {
            if (state.query != shownQuery) searchList.scrollToItem(0)
            shownQuery = state.query
        }
    }
    // Only Undo has a deadline. Give it the whole slot so a second notice cannot cover
    // the toolbar. When Undo ends, show the current notice, if it still applies.
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = colors.background,
        topBar = {
            Column {
                HomeBar(state, phone, listedFolders, folder, {
                    selected = it
                    homeList.requestScrollToItem(0)
                }, closeSearch, onQuery, onSettings)
                if (folder != null && !state.searching && !phone) {
                    Text(folder.ifEmpty { "/" }, Modifier.padding(start = 52.dp, end = 16.dp, bottom = 8.dp),
                        style = MaterialTheme.typography.bodyMedium, color = colors.primary,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                HorizontalDivider(color = colors.outlineVariant)
            }
        },
        bottomBar = {
            Column {
                val offer = state.undo
                if (offer == null) {
                    postNotice()
                } else {
                    UndoBar(
                        offer,
                        online = state.online,
                        working = offer.id in state.working,
                        onUndo = onUndo,
                        modifier = Modifier.testTag("home-snackbar"),
                    )
                }
                if (!state.searching || WindowInsets.ime.getBottom(LocalDensity.current) == 0) {
                    HomeNavigation(
                        state.searching, phone, count, failures.size + state.unreadable, docked,
                        home = { showPhone(false) },
                        search = { if (!state.searching) onSearch() },
                        queue = { showPhone(true) },
                        write = onNewPost,
                    )
                }
            }
        },
        floatingActionButton = {
            if (!state.searching && !docked && (showWrite || posts.isEmpty() || phone)) WriteButton(onNewPost)
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val page = maxHeight
                LazyColumn(
                    state = shown,
                    modifier = Modifier.fillMaxSize(),
                    // Let the last action scroll clear of the floating pencil.
                    contentPadding = PaddingValues(
                        bottom = if (!state.searching && !docked && (posts.isNotEmpty() || banner || count > 0)) {
                            88.dp
                        } else {
                            0.dp
                        },
                    ),
                ) {
                    state.problem?.let { problem ->
                        item(key = "home-problem-banner") {
                            ProblemBanner(problem, onRefresh, onSettings, onFix)
                        }
                    }
                    if (warning) {
                        item(key = "attention") {
                            AttentionBanner(failures, state.unreadable) { showPhone(true) }
                        }
                    }
                    if (phone && !state.searching) {
                        if (count == 0) {
                            item {
                                EmptyState(stringResource(R.string.home_phone_empty), stringResource(R.string.home_phone_help),
                                    false, Modifier.heightIn(min = page).padding(top = 24.dp, bottom = 96.dp), refreshSemantics)
                            }
                        } else item(key = "home-outbox-card") {
                            OnPhoneCard(
                                rows = state.outbox,
                                preview = preview,
                                unreadable = state.unreadable,
                                working = state.working,
                                onTap = onOutboxTap,
                                onAction = { row ->
                                    if (row.action == RowAction.Resolve) resolving = row.question() else onOutboxAction(row)
                                },
                                onEdit = onOutboxEdit,
                                onDiscard = { discarding = it },
                            )
                        }
                    } else {
                        if (posts.isEmpty() && (!state.refreshing || state.searching)) {
                            item(key = "home-empty-text") {
                                // Alone on the page the empty state sits a little above the middle, as drawn. It is at least
                                // the page high, never fixed to it, so a block taller than the page scrolls instead of being cut.
                                val modifier = when {
                                    banner || warning -> Modifier.heightIn(min = 128.dp).padding(vertical = 24.dp)
                                    state.searching -> Modifier.heightIn(min = page).padding(vertical = 24.dp)
                                    else -> Modifier.heightIn(min = page).padding(top = 24.dp, bottom = 96.dp)
                                }
                                if (folder != null && !state.searching) {
                                    EmptyState(stringResource(R.string.home_folder_empty), stringResource(R.string.home_folder_help),
                                        false, modifier, refreshSemantics)
                                } else EmptyHome(state, modifier, refreshSemantics)
                            }
                        }
                        itemsIndexed(posts, key = { _, post -> "post:${post.path}" }) { index, post ->
                            if (index > 0) {
                                HorizontalDivider(Modifier.testTag("site-rule"), color = colors.outlineVariant)
                            }
                            val date = post.link?.date?.let(PostDate::localDate) // the day the author wrote, as in the public address
                            val dateLabel = date?.format(if (date.year == today.year) shortDate else longDate)
                            val working = post.deleteKey() in state.working
                            val visit = if (post.draft || !post.downloaded || working) null
                                else address(post)?.let { url -> { onVisit(url) } }
                            Box(Modifier.fillMaxWidth()) {
                                val owner = PostFiles.owner(post.path, listedFolders)
                                PostRow(
                                    post, dateLabel, post.path in state.sentPaths, refreshSemantics, { row, modifier ->
                                        // LazyColumn can compose a row before it enters the viewport.
                                        val visible by remember(shown, row.path) {
                                            derivedStateOf { shown.layoutInfo.visibleItemsInfo.any { it.key == "post:${row.path}" } }
                                        }
                                        postPreview(row, modifier, visible)
                                    }, onPost, visit, working,
                                    owner, showFolder = listedFolders.size > 1 && (folder == null || state.searching),
                                    compact = state.searching,
                                )
                                Box(Modifier.align(Alignment.TopEnd)) {
                                    PostMenu(post, working, { onPost(post) }, visit) {
                                        if (!onReserved(post)) deleting = post.question()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    // The author a row's action Author asks for: the composer's dialog and sentence, keyed by the ask's edit id, so what was
    // typed survives a rotation and a failed save, and a new ask starts empty.
    state.author?.let { ask ->
        AuthorDialog(
            editKey = ask.editId,
            initialName = "",
            initialEmail = "",
            saving = ask.saving,
            failed = ask.failed,
            sentence = stringResource(R.string.composer_author_help),
            onDismiss = { onAuthorDismiss(ask.editId) },
            onSave = { name, email -> onAuthorSave(ask.editId, name, email) },
        )
    }
    if (delete != null) DeleteQuestion(delete, { deleting = null }) {
        if (deleting == delete.question()) {
            deleting = null
            onDelete(delete)
        }
    }
    if (conflict != null) ResolveQuestion(conflict, { resolving = null }) { choice ->
        if (resolving != null && resolving == conflict.question()) {
            resolving = null
            onResolve(conflict, choice)
        }
    }
    if (asked != null) {
        DiscardDialog(
            text = asked.text,
            phoneOnly = asked.phoneOnlyDiscard,
            editing = asked.editing,
            deleting = asked.deleting,
            mayHaveLanded = asked.mayHaveLanded,
            onCancel = { discarding = null },
            onDiscard = {
                // Once: a second tap before the dialog is gone finds the question answered.
                if (discarding == asked.id) {
                    discarding = null
                    onOutboxDiscard(asked.id)
                }
            },
        )
    }
}

private class ListStart(var banner: Boolean, var warning: Boolean, var firstPost: String?)

/**
 * The Undo bar (E.4, D.6), a function of the state, drawn as the stock snackbar draws in the scaffold's slot: while the
 * state holds [offer], and gone the moment it does not (at its deadline, or once Undo has opened the post). No snackbar
 * queue holds it, so a tap does not use it up: after a refusal Undo can be tapped again. While the item is [working] (its
 * Undo runs), the action keeps its colour, place and width, takes no tap, and an 18 dp ring stands over its label, which
 * keeps its place and stays the button's name but is not drawn. Online it says Sending, offline what will happen.
 */
@Composable
private fun UndoBar(offer: UndoOffer, online: Boolean, working: Boolean, onUndo: (UndoOffer) -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Snackbar(
        modifier = modifier.padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        action = {
            TextButton(
                onClick = { onUndo(offer) },
                modifier = Modifier.semantics { if (working) progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate },
                enabled = !working,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = colors.inversePrimary,
                    disabledContentColor = colors.inversePrimary,
                ),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    // Not alpha: a node drawn fully transparent is left out by accessibility services.
                    Text(stringResource(R.string.home_undo), modifier = Modifier.drawWithContent { if (!working) drawContent() })
                    if (working) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp).testTag("home-undo-working").clearAndSetSemantics {},
                            color = LocalContentColor.current,
                            strokeWidth = 2.dp,
                        )
                    }
                }
            }
        },
    ) {
        Text(stringResource(when {
            offer.scheduled -> R.string.send_scheduled
            offer.deleting -> if (online) R.string.home_deleting else R.string.home_will_delete
            online -> R.string.home_sending
            else -> R.string.home_will_send
        }))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeBar(
    state: HomeState,
    phone: Boolean,
    folders: List<String>,
    selected: String?,
    choose: (String?) -> Unit,
    onCloseSearch: () -> Unit,
    onQuery: (String) -> Unit,
    onSettings: () -> Unit,
) {
    TopAppBar(
        title = {
            if (state.searching) {
                HomeQueryField(state.query, state.searchSessionId, onQuery)
            } else {
                SiteTitle(state.siteName, phone, folders, selected, choose)
            }
        },
        navigationIcon = {
            if (state.searching) {
                IconButton(onClick = onCloseSearch, modifier = Modifier.size(48.dp)) {
                    Icon(SearchBackIcon, contentDescription = stringResource(R.string.home_close_search))
                }
            }
        },
        actions = {
            if (state.searching) {
                IconButton(
                    onClick = { onQuery("") },
                    modifier = Modifier.size(48.dp),
                    enabled = state.query.isNotEmpty(),
                    // The field's clear icon stays quiet, as drawn.
                    colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                ) {
                    Icon(HomeCloseIcon, contentDescription = stringResource(R.string.home_clear))
                }
            } else {
                IconButton(onClick = onSettings, modifier = Modifier.size(48.dp).testTag("nav-settings")) {
                    Icon(SettingsIcon, contentDescription = stringResource(R.string.setup_settings))
                }
            }
        },
        expandedHeight = AppBarHeight,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
            actionIconContentColor = MaterialTheme.colorScheme.onSurface,
        ),
    )
}

@Composable
private fun HomeQueryField(query: String, sessionId: String, onQuery: (String) -> Unit) {
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val label = stringResource(R.string.home_search_posts)
    var previousQuery by remember(sessionId) { mutableStateOf(query) }
    var lastReported by remember(sessionId) { mutableStateOf(query) }
    // Rotation can save the screen between an IME commit and its next frame.
    // Both the open search and its model query must still match the edit.
    val editor = rememberSaveable(sessionId, saver = listSaver<TextFieldState, String>(
        save = { listOf(sessionId, lastReported, it.text.toString()) },
        restore = { saved ->
            val matches = saved.size == 3 && saved[0] == sessionId && saved[1] == query
            TextFieldState(if (matches) saved[2] else query)
        },
    )) { TextFieldState(query) }
    val text = editor.text.toString()
    SideEffect {
        if (previousQuery != query) {
            previousQuery = query
            if (query != lastReported) {
                // A replacement from the owner resets selection and composition. An echo of our
                // own edit must leave both untouched, even if the IME has already continued typing.
                editor.setTextAndPlaceCursorAtEnd(query)
                lastReported = query
                return@SideEffect
            }
        }
        if (text != lastReported) {
            lastReported = text
            onQuery(text)
        }
    }
    BasicTextField(
        state = editor,
        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester).testTag("home-query")
            .semantics { contentDescription = label },
        lineLimits = TextFieldLineLimits.SingleLine,
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorator = { input ->
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                if (editor.text.isEmpty()) Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
                input()
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        onKeyboardAction = { keyboard?.hide() },
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
    )
    LaunchedEffect(focusRequester) {
        focusRequester.requestFocus()
        keyboard?.show()
    }
}

@Composable
private fun EmptyHome(state: HomeState, modifier: Modifier, refreshSemantics: Modifier) {
    EmptyState(
        headline = if (state.searching && state.query.isNotBlank()) {
            stringResource(R.string.home_no_matches, state.query)
        } else {
            stringResource(R.string.home_no_posts)
        },
        text = stringResource(if (state.searching) R.string.home_search_help else R.string.home_empty_help),
        mark = !state.searching,
        modifier = modifier,
        headlineModifier = refreshSemantics,
    )
}

internal fun homeThumbnail(large: Boolean): Modifier =
    Modifier.size(if (large) 60.dp else 48.dp).clip(RoundedCornerShape(8.dp)).testTag("home-thumbnail")

/** Empty preview slots emit no layout node. Keep the text at full width when the image is unavailable. */
@Composable
internal fun WithThumbnail(modifier: Modifier, photo: DraftPhoto?, preview: PhotoPreview, content: @Composable () -> Unit) {
    val large = LocalDensity.current.fontScale > 1.3f
    val thumb = homeThumbnail(large)
    if (photo == null) {
        Column(modifier) { content() }
    } else if (large) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column { content() }
            preview(photo, thumb)
        }
    } else {
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) { content() }
            preview(photo, thumb)
        }
    }
}

@Composable
private fun ProblemBanner(problem: HomeProblem, onRefresh: () -> Unit, onSettings: () -> Unit, onFix: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val message = when (problem) {
        is HomeProblem.KeyChanged -> stringResource(R.string.home_key_changed)
        HomeProblem.ServerNotTrusted -> stringResource(R.string.home_server_not_trusted)
        HomeProblem.KeyUnreadable -> stringResource(R.string.home_key_unreadable)
        HomeProblem.SignInRefused -> stringResource(R.string.home_sign_in_refused)
        is HomeProblem.Redirected -> problem.host?.let { stringResource(R.string.home_redirected_host, it) }
            ?: stringResource(R.string.home_redirected)
        HomeProblem.SecureConnectionFailed -> stringResource(R.string.setup_https_failed)
        HomeProblem.NoFilter -> stringResource(R.string.setup_no_filter)
        HomeProblem.CheckFolder -> stringResource(R.string.child_reload)
        HomeProblem.Failed -> stringResource(R.string.home_refresh_failed)
    }
    val (action, callback) = when (problem) {
        HomeProblem.CheckFolder -> R.string.child_refresh to onFix
        is HomeProblem.KeyChanged -> R.string.setup_settings to onSettings
        HomeProblem.ServerNotTrusted, HomeProblem.KeyUnreadable, HomeProblem.SignInRefused, HomeProblem.NoFilter -> R.string.home_fix to onFix
        is HomeProblem.Redirected, HomeProblem.SecureConnectionFailed, HomeProblem.Failed -> R.string.home_retry to onRefresh
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp)
            .testTag("home-problem").semantics { liveRegion = LiveRegionMode.Polite },
        shape = MaterialTheme.shapes.medium,
        color = colors.errorContainer,
        contentColor = colors.onErrorContainer,
    ) {
        Column(Modifier.padding(start = 12.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)) {
            ActionLine(
                icon = { Icon(WpisnikIcons.Problem, contentDescription = null, modifier = Modifier.size(20.dp)) },
                message = { Text(message, style = MaterialTheme.typography.bodyMedium) },
                action = {
                    TextButton(
                        onClick = callback,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = colors.onErrorContainer),
                    ) {
                        Text(stringResource(action))
                    }
                },
            )
            if (problem is HomeProblem.KeyChanged) {
                val style = PostType.codeSmall
                Column(Modifier.padding(start = 28.dp, end = 4.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        problem.pinned?.let { stringResource(R.string.setup_key_before, it.fingerprint) }
                            ?: stringResource(R.string.setup_key_before_unreadable),
                        style = style,
                    )
                    Text(stringResource(R.string.setup_key_now, problem.offered.fingerprint), style = style)
                }
            }
        }
    }
}

// Outline icons of the Home bar that the shared set does not have.
internal fun homeIcon(name: String, path: String, autoMirror: Boolean = false): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = autoMirror).addPath(
        pathData = PathParser().parsePathString(path).toNodes(),
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()

internal val SearchIcon = homeIcon("Search", "M16 10.5a5.5 5.5 0 1 0-11 0 5.5 5.5 0 1 0 11 0M15 15l5 5")
private val SearchBackIcon = homeIcon("Back", "M20 12H4M11 5l-7 7 7 7", autoMirror = true)
internal val HomeCloseIcon = homeIcon("Close", "M6 6l12 12M18 6L6 18")
private val SettingsIcon = homeIcon(
    "Settings",
    "M15.2 12a3.2 3.2 0 1 0-6.4 0 3.2 3.2 0 1 0 6.4 0M19.4 13.5a7.6 7.6 0 0 0 0-3l2-1.5-2-3.4-2.3.9" +
        "a7.6 7.6 0 0 0-2.6-1.5L14 2.5h-4l-.5 2.5a7.6 7.6 0 0 0-2.6 1.5l-2.3-.9-2 3.4 2 1.5a7.6 7.6 0 0 0 0 3" +
        "l-2 1.5 2 3.4 2.3-.9a7.6 7.6 0 0 0 2.6 1.5l.5 2.5h4l.5-2.5a7.6 7.6 0 0 0 2.6-1.5l2.3.9 2-3.4z",
)
