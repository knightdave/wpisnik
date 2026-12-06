package pl.rycerz.wpisnik.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.data.rowText
import pl.rycerz.wpisnik.ui.theme.AppBarHeight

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
) {
    val colors = MaterialTheme.colorScheme
    val keyboard = LocalSoftwareKeyboardController.current
    val closeSearch = {
        keyboard?.hide()
        onCloseSearch()
    }
    BackHandler(enabled = state.searching, onBack = closeSearch)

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
    val homeList = rememberLazyListState()
    val searchList = rememberLazyListState()
    if (state.searching) {
        LaunchedEffect(state.query) { searchList.scrollToItem(0) }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = colors.background,
        topBar = { HomeBar(state, onSearch, closeSearch, onQuery, onSettings) },
        floatingActionButton = {
            if (!state.searching) {
                FloatingActionButton(
                    onClick = onNewPost,
                    containerColor = colors.tertiaryContainer,
                    contentColor = colors.onTertiaryContainer,
                ) {
                    Icon(PenIcon, contentDescription = stringResource(R.string.new_post))
                }
            }
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            LazyColumn(
                state = if (state.searching) searchList else homeList,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = if (!state.searching && state.posts.isNotEmpty()) 88.dp else 0.dp),
            ) {
                state.problem?.let { problem ->
                    item(key = "home-problem-banner") {
                        ProblemBanner(problem, onRefresh, onSettings, onFix)
                    }
                }
                if (state.posts.isEmpty() && (!state.refreshing || state.searching)) {
                    item(key = "home-empty-text") {
                        val modifier = if (state.problem == null) Modifier.fillParentMaxHeight() else Modifier.heightIn(min = 128.dp)
                        EmptyHome(state, modifier, refreshSemantics)
                    }
                }
                itemsIndexed(state.posts, key = { _, post -> "post:${post.path}" }) { index, post ->
                    if (index == 0) HorizontalDivider(color = colors.outlineVariant)
                    val date = post.date?.let { Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate() }
                    PostRow(post, date?.format(if (date.year == today.year) shortDate else longDate), refreshSemantics)
                    HorizontalDivider(color = colors.outlineVariant)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeBar(
    state: HomeState,
    onSearch: () -> Unit,
    onCloseSearch: () -> Unit,
    onQuery: (String) -> Unit,
    onSettings: () -> Unit,
) {
    TopAppBar(
        title = {
            if (state.searching) {
                HomeQueryField(state.query, state.searchSessionId, onQuery)
            } else {
                Text(state.siteName, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                ) {
                    Icon(HomeCloseIcon, contentDescription = stringResource(R.string.home_clear))
                }
            } else {
                IconButton(onClick = onSearch, modifier = Modifier.size(48.dp)) {
                    Icon(SearchIcon, contentDescription = stringResource(R.string.home_search))
                }
                IconButton(onClick = onSettings, modifier = Modifier.size(48.dp).testTag("nav-settings")) {
                    Icon(SettingsIcon, contentDescription = stringResource(R.string.setup_settings))
                }
            }
        },
        expandedHeight = AppBarHeight,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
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
    Box(modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (state.searching && state.query.isNotBlank()) {
                    stringResource(R.string.home_no_matches, state.query)
                } else {
                    stringResource(R.string.home_no_posts)
                },
                modifier = refreshSemantics,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 20.sp),
                textAlign = TextAlign.Center,
            )
            if (!state.searching) {
                Text(
                    stringResource(R.string.home_empty_help),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.sizeIn(maxWidth = 264.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PostRow(post: PostMeta, date: String?, refreshSemantics: Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            if (post.downloaded) post.rowText() else post.path.substringAfterLast('/'),
            modifier = refreshSemantics.testTag("post-row"),
            style = MaterialTheme.typography.bodyLarge,
            color = colors.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (!post.downloaded || post.draft || date != null || post.language != null || post.photos > 0) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                if (!post.downloaded) {
                    RowChip(CloudOffIcon, stringResource(R.string.home_not_downloaded))
                } else {
                    if (post.draft) RowChip(DraftIcon, stringResource(R.string.home_draft))
                    date?.let { RowMeta(it) }
                    post.language?.let { RowMeta(it.uppercase()) }
                    if (post.photos > 0) {
                        RowMeta(pluralStringResource(R.plurals.home_photos, post.photos, post.photos))
                    }
                }
            }
        }
    }
}

@Composable
private fun RowMeta(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun RowChip(icon: ImageVector, label: String) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = CircleShape, color = Color.Transparent, border = BorderStroke(1.dp, colors.outline)) {
        Row(
            Modifier.heightIn(min = 24.dp).padding(start = 6.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp), tint = colors.onSurfaceVariant)
            RowMeta(label)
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
        HomeProblem.Failed -> stringResource(R.string.home_refresh_failed)
    }
    val (action, callback) = when (problem) {
        is HomeProblem.KeyChanged -> R.string.setup_settings to onSettings
        HomeProblem.ServerNotTrusted, HomeProblem.KeyUnreadable, HomeProblem.SignInRefused -> R.string.home_fix to onFix
        is HomeProblem.Redirected, HomeProblem.Failed -> R.string.home_retry to onRefresh
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp)
            .testTag("home-problem").semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(12.dp),
        color = colors.errorContainer,
        contentColor = colors.onErrorContainer,
    ) {
        Column(Modifier.padding(start = 12.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)) {
            BannerLine(
                icon = { Icon(ProblemIcon, contentDescription = null, modifier = Modifier.size(20.dp)) },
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
                val style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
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

/**
 * Icon, message and action in one row while the message keeps at least half the row and its longest word whole.
 * Otherwise (large text on a narrow screen) the action moves under the message, at the end.
 */
@Composable
private fun BannerLine(icon: @Composable () -> Unit, message: @Composable () -> Unit, action: @Composable () -> Unit) {
    val lineHeight = MaterialTheme.typography.bodyMedium.lineHeight
    Layout(contents = listOf(icon, message, action)) { (iconPart, messagePart, actionPart), constraints ->
        val width = constraints.maxWidth
        val gap = 8.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val iconPlaceable = iconPart.single().measure(loose)
        val actionPlaceable = actionPart.single().measure(loose.copy(maxWidth = (width - iconPlaceable.width - gap).coerceAtLeast(0)))
        val messageItem = messagePart.single()
        val inlineWidth = (width - iconPlaceable.width - actionPlaceable.width - 2 * gap).coerceAtLeast(0)
        val wordWidth = messageItem.minIntrinsicWidth(constraints.maxHeight)
        if (inlineWidth >= width / 2 && inlineWidth >= wordWidth) {
            val text = messageItem.measure(loose.copy(minWidth = inlineWidth, maxWidth = inlineWidth))
            val height = maxOf(iconPlaceable.height, text.height, actionPlaceable.height)
            layout(width, height) {
                iconPlaceable.placeRelative(0, Alignment.CenterVertically.align(iconPlaceable.height, height))
                text.placeRelative(iconPlaceable.width + gap, Alignment.CenterVertically.align(text.height, height))
                actionPlaceable.placeRelative(width - actionPlaceable.width, Alignment.CenterVertically.align(actionPlaceable.height, height))
            }
        } else {
            val textWidth = (width - iconPlaceable.width - gap).coerceAtLeast(0)
            val text = messageItem.measure(loose.copy(minWidth = textWidth, maxWidth = textWidth))
            // The first line sits where a one-line message would sit beside the 48 dp action, the icon centred on it.
            val line = lineHeight.roundToPx()
            val top = ((48.dp.roundToPx() - line) / 2).coerceAtLeast(0)
            layout(width, top + text.height + actionPlaceable.height) {
                iconPlaceable.placeRelative(0, top + ((line - iconPlaceable.height) / 2).coerceAtLeast(0))
                text.placeRelative(iconPlaceable.width + gap, top)
                actionPlaceable.placeRelative(width - actionPlaceable.width, top + text.height)
            }
        }
    }
}

// Outline icons from the Home mockups, with matching search and cloud-off symbols.
private fun homeIcon(name: String, path: String, autoMirror: Boolean = false): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = autoMirror).addPath(
        pathData = PathParser().parsePathString(path).toNodes(),
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()

private val SearchIcon = homeIcon("Search", "M16 10.5a5.5 5.5 0 1 0-11 0 5.5 5.5 0 1 0 11 0M15 15l5 5")
private val SearchBackIcon = homeIcon("Back", "M20 12H4M11 5l-7 7 7 7", autoMirror = true)
internal val HomeCloseIcon = homeIcon("Close", "M6 6l12 12M18 6L6 18")
private val SettingsIcon = homeIcon(
    "Settings",
    "M15.2 12a3.2 3.2 0 1 0-6.4 0 3.2 3.2 0 1 0 6.4 0M19.4 13.5a7.6 7.6 0 0 0 0-3l2-1.5-2-3.4-2.3.9" +
        "a7.6 7.6 0 0 0-2.6-1.5L14 2.5h-4l-.5 2.5a7.6 7.6 0 0 0-2.6 1.5l-2.3-.9-2 3.4 2 1.5a7.6 7.6 0 0 0 0 3" +
        "l-2 1.5 2 3.4 2.3-.9a7.6 7.6 0 0 0 2.6 1.5l.5 2.5h4l.5-2.5a7.6 7.6 0 0 0 2.6-1.5l2.3.9 2-3.4z",
)
private val PenIcon = homeIcon("Pen", "M4 20h4L19.5 8.5l-4-4L4 16zM13.5 6.5l4 4")
private val DraftIcon = homeIcon(
    "Draft",
    "M3 3l18 18M10.6 10.6a2 2 0 0 0 2.8 2.8M9.8 5.8a9.3 9.3 0 0 1 2.2-.3c6 0 9.5 6.5 9.5 6.5a17 17 0 0 1-2.7 3.3" +
        "M6 7.4A17 17 0 0 0 2.5 12s3.5 6.5 9.5 6.5c1.6 0 3-.5 4.3-1.2",
)
private val CloudOffIcon = homeIcon("Cloud off", "M3 3l18 18M6 17a4 4 0 0 1-1-8m3-2a6 6 0 0 1 11 4 3 3 0 0 1 1 6M6 17h10")
private val ProblemIcon = homeIcon("Problem", "M21 12a9 9 0 1 0-18 0 9 9 0 1 0 18 0M12 7.5V13M12 16.3v.2")
