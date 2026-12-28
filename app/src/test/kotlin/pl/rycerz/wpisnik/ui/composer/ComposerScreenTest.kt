package pl.rycerz.wpisnik.ui.composer

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PhotoTarget
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.StripPhoto
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.SendOutcome
import pl.rycerz.wpisnik.photos.PhotoFailure
import pl.rycerz.wpisnik.photos.ShareProblem
import pl.rycerz.wpisnik.ui.Preview
import pl.rycerz.wpisnik.ui.ShareFailure
import pl.rycerz.wpisnik.ui.ShareProgress
import pl.rycerz.wpisnik.ui.SharePrompt
import pl.rycerz.wpisnik.ui.assertDialogTitleWhole
import pl.rycerz.wpisnik.ui.assertInsidePanel
import pl.rycerz.wpisnik.ui.assertNamedDialog
import pl.rycerz.wpisnik.ui.assertSharedDialog
import pl.rycerz.wpisnik.ui.assertTarget48
import pl.rycerz.wpisnik.ui.assertTextsWhole
import pl.rycerz.wpisnik.ui.captureWindows
import pl.rycerz.wpisnik.ui.parts.textLayout
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.show
import pl.rycerz.wpisnik.ui.target
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme
import pl.rycerz.wpisnik.ui.windowShot
import pl.rycerz.wpisnik.workedExample

private const val POST = "src/content/post"
private const val NOTES = "src/content/notes"
private const val FERRY = "Prom spóźnił się dwie godziny. Siedzimy na nabrzeżu, jemy **czereśnie z papierowej torby** i nikt się " +
    "nigdzie nie spieszy."
private const val FERRY_TITLE = "Prom spóźnił się dwie godziny"
private const val FOG = "Fog on the pass this morning. We waited an hour with tea from the flask, then the road simply appeared."
private const val FOG_TITLE = "Fog on the pass this morning"
private const val TYRE_TITLE = "Three days on the coast road, one flat tyre"
private const val LONG_TITLE = "Three days on the coast road, one flat tyre and a very patient shopkeeper"
private const val TYRE_DESCRIPTION = "The tyre gave up outside a village with one shop and no garage. The shop sold bread, nails and " +
    "patches, so we stayed for tea and a long talk about the weather on the coast road."
private const val PACK_TITLE = "What I pack for a week without a laptop"

/** The writing state: a heading, bold, a link and the hashtag block being typed, so every style of D.11 is on the page. */
private const val WRITING = "$FERRY\n\n## Rozkład\n\nNowy jest na [stronie przystani](https://example.org/rozklad).\n\n#podroz #wybrzeze #pr"

/** Lets every edit through: the screen tests that do not need the view model's freeze. */
private val open = object : InputTransformation {
    override fun TextFieldBuffer.transformInput() = Unit
}

/** A hardware key as a phone's key map reads it: a key pressed with Ctrl types no character (Robolectric's map ignores Ctrl). */
private class HardwareKey(time: Long, action: Int, code: Int, meta: Int) : KeyEvent(time, time, action, code, 0, meta) {
    override fun getUnicodeChar(): Int = if (isCtrlPressed) 0 else super.getUnicodeChar()
}

private const val CTRL = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
private const val SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON

/** An outbox whose calls can be held and whose answers are set by the test. */
private class HeldOutbox : ComposerOutbox {
    @Volatile var hold: CountDownLatch? = null
    @Volatile var saveFails = false
    @Volatile var answer: SendOutcome = SendOutcome.NoAuthor

    override fun saveDraft(id: String?, draft: PostDraft): String? {
        hold?.await(30, TimeUnit.SECONDS)
        return if (saveFails) null else id ?: "draft-1"
    }

    override fun send(id: String, draft: PostDraft, dueAt: OffsetDateTime?): SendOutcome {
        hold?.await(30, TimeUnit.SECONDS)
        return answer
    }

    override fun discard(id: String) = true
    override fun draft(id: String): PostDraft? = null
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ComposerScreenTest {
    @get:Rule val rule = createComposeRule()

    private val base = ComposerState(
        loaded = true, folders = listOf(POST, NOTES), folder = POST, folderKnown = true, languageShown = true,
        languages = listOf("en", "pl"), language = "en", visibilityShown = true, draftAllowed = true, draft = false,
        titleLimit = 60, hasDescription = true, autoTitle = "", autoDescription = "", fieldsOpen = false, errors = emptyMap(),
        canSend = false, busy = null, suggestions = emptyList(), author = null, message = null, closed = false,
    )
    private val polish = base.copy(
        folders = listOf("src/content/wpisy", "src/content/notatki"), folder = "src/content/wpisy", language = "pl",
        autoTitle = FERRY_TITLE, canSend = true,
    )
    private val writing = base.copy(language = "pl", autoTitle = FERRY_TITLE, canSend = true, suggestions = listOf("prom", "przystan", "prowiant"))

    private fun field(text: String = "") = TextFieldState(text, TextRange(text.length))

    // Empty title and description fields for the tests that do not type into them.
    private val noTitle = field()
    private val noDescription = field()

    private var colors: ColorScheme? = null
    private lateinit var view: View
    private lateinit var inputMode: InputModeManager
    private val calls = mutableListOf<String>()
    private val friday = ZonedDateTime.parse("2027-03-26T14:10+01:00[Europe/Warsaw]")

    @Composable
    private fun Screen(
        state: ComposerState,
        text: TextFieldState,
        title: TextFieldState = noTitle,
        description: TextFieldState = noDescription,
        gate: InputTransformation = open,
        originalPreview: OriginalPreview = { OriginalImage.Unavailable },
        clock: @Composable () -> ZonedDateTime = { friday },
    ) {
        colors = MaterialTheme.colorScheme
        view = LocalView.current
        ComposerScreen(
            state, text, title, description, gate, frozen = { false },
            onClose = { calls += "close" },
            onFolder = { calls += "folder:$it" },
            onLanguage = { calls += "language:$it" },
            onDraft = { calls += "draft:$it" },
            onToggleFields = { calls += "toggle" },
            onSuggestion = { calls += "tag:$it" },
            onSend = { calls += "send" },
            onAuthorSave = { name, email -> calls += "author:$name:$email" },
            onAuthorDismiss = { calls += "dismiss" },
            onMessageShown = { calls += "shown" },
            onRetrySave = { calls += "retry" },
            onTime = { calls += "time:$it" },
            timeSource = clock,
            photoActions = PhotoActions(
                choose = { camera, atCursor -> calls += (if (camera) "camera" else "choose") + if (atCursor) ":cursor" else "" },
                describeOriginal = { i, caption -> calls += "original:$i:$caption" },
                describe = { i, caption -> calls += "describe:$i:$caption" },
                place = { i, caption -> calls += "place:$i:$caption" },
                remove = { calls += "remove:$it" },
                undo = { calls += "undo" },
                folders = { calls += "folders" },
            ),
            preview = { photo, modifier -> TestPhoto(photo, modifier) },
            originalPreview = originalPreview,
        )
    }


    private fun setScreen(state: ComposerState, text: TextFieldState, title: TextFieldState = noTitle, description: TextFieldState = noDescription) =
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, text, title, description) } }

    // The states of the pictures that have a Polish twin, defined once, so the two pictures of a pair cannot drift apart.
    private val fogState = base.copy(autoTitle = FOG_TITLE, canSend = true)
    private val visibilityMenuState = fogState.copy(folder = NOTES, draftAllowed = false)

    @Composable
    private fun FieldsOpenScreen() = Screen(
        base.copy(fieldsOpen = true, autoTitle = TYRE_TITLE, canSend = true, autoDescription = TYRE_DESCRIPTION),
        field("## The tyre\n\nIt gave up outside a village with one shop and no garage. The shop sold bread, nails and *patches*.\n\n#travel #coast"),
        title = field(TYRE_TITLE),
    )

    @Composable
    private fun DraftScreen() = Screen(
        base.copy(draft = true, canSend = true, autoTitle = "A phone, a folding keyboard and a paper notebook for the days when even"),
        field("A phone, a folding keyboard and a paper notebook for the days when even that is too much.\n\nThe list is short on purpose.\n\n#travel #tools"),
        title = field(PACK_TITLE),
    )

    @Composable
    private fun AuthorDialogScreen() = Screen(base.copy(autoTitle = FOG_TITLE, author = AuthorAsk(1, saving = false, failed = false)), field(FOG))

    @Composable
    private fun TitleTooLongScreen() = Screen(
        base.copy(
            fieldsOpen = true, errors = mapOf(ComposerField.Title to FieldError.TitleTooLong(60, LONG_TITLE.length)),
            autoTitle = "The tyre gave up outside a village with one shop and no garage",
            autoDescription = "The tyre gave up outside a village with one shop and no garage.",
        ),
        field("The tyre gave up outside a village with one shop and no garage."),
        title = field(LONG_TITLE),
    )

    @Composable
    private fun SendFailedScreen() = Screen(fogState.copy(message = ComposerMessage.SendFailed), field(FOG))

    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = false)
    private fun bounds(interaction: SemanticsNodeInteraction): Rect = interaction.fetchSemanticsNode().boundsInRoot
    private fun dp(value: Float) = value * rule.onRoot().fetchSemanticsNode().layoutInfo.density.density

    private val photos = List(4) { i -> DraftPhoto((i + 1).toString().repeat(64), "webp",
        if (i == 0) "Green hills above the bay" else "") }
    private val pictured = writing.copy(suggestions = emptyList(), photos = photos)

    private val existing = base.copy(updating = true, folders = listOf(POST), canSend = true)

    private val weather = "Weather at the pier"
    private val coast = "Low tide just before six.\n\nThe boats were resting on the sand.\n\n#coast #morning"
    private val withBoat = existing.copy(originals = listOf(StripPhoto(0, "Fishing boats at low tide")), originalCount = 1)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun existingPhotoIsKeptWhenTheTileReturnsOffline() = kotlinx.coroutines.test.runTest {
        val online = kotlinx.coroutines.flow.MutableStateFlow(true)
        val picture = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
        var attempts = 0
        val images = originalImages(online) {
            attempts++
            picture.takeIf { online.value }
        }.stateIn(backgroundScope, SharingStarted.WhileSubscribed(5_000), OriginalImage.Loading)
        val first = backgroundScope.launch { images.collect {} }
        runCurrent()
        assertTrue(images.value is OriginalImage.Ready)
        first.cancel()
        advanceTimeBy(6_000)
        online.value = false
        val seen = mutableListOf<OriginalImage>()
        backgroundScope.launch { images.collect { seen.add(it) } }
        runCurrent()
        assertEquals(1, attempts)
        assertTrue(seen.single() is OriginalImage.Ready)
    }

    @Test fun existingPhotoWaitsForBytesAndRecoversOnReconnect() {
        val online = kotlinx.coroutines.flow.MutableStateFlow(false)
        val answer = CompletableDeferred<Unit>()
        var attempts = 0
        val picture = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
        val images = originalImages(online) {
            attempts++
            answer.await()
            if (online.value) picture.asImageBitmap() else null
        }
        val text = field(coast)
        val title = field(weather)
        rule.setContent {
            WpisnikTheme {
                Screen(withBoat, text, title, originalPreview = { images.collectAsState(OriginalImage.Loading).value })
            }
        }
        val tile = node("original-edit-0")
        val start = tile.fetchSemanticsNode().boundsInRoot.width
        node("original-loading-0").assertIsDisplayed()
        rule.onNodeWithText("Photo unavailable", useUnmergedTree = true).assertDoesNotExist()
        answer.complete(Unit)
        rule.waitForIdle()
        rule.onNodeWithText("Photo unavailable", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(1, attempts)
        online.value = true
        rule.waitForIdle()
        node("original-loading-0").assertDoesNotExist()
        assertEquals(start, tile.fetchSemanticsNode().boundsInRoot.width)
        assertEquals(2, attempts)
        online.value = false
        rule.waitForIdle()
        assertEquals(2, attempts)
        assertEquals(coast, text.text.toString())
    }

    @Test fun goldenExistingPhoto() {
        val picture = android.graphics.Bitmap.createBitmap(128, 128, android.graphics.Bitmap.Config.ARGB_8888)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        with(android.graphics.Canvas(picture)) {
            drawColor(0xff9db7c4.toInt())
            paint.color = 0xff5e7f63.toInt()
            rotate(-9f, 64f, 64f)
            drawRect(-32f, 61f, 160f, 160f, paint)
            paint.color = 0xff3f5a47.toInt()
            drawRect(-32f, 91f, 160f, 160f, paint)
        }
        val bitmap = picture.asImageBitmap()
        rule.shot("composer-existing-photo") { Screen(withBoat, field(coast), field(weather), originalPreview = { OriginalImage.Ready(bitmap) }) }
        node("original-edit-0").assertIsDisplayed()
        node("original-remove-0").assertIsDisplayed()
        rule.assertTextsWhole()
    }

    @Test fun goldenExistingOffline() {
        rule.shot("composer-existing-offline") { Screen(withBoat, field(coast), field(weather)) }
        rule.onNodeWithText("Fishing boats at low tide", useUnmergedTree = true).assertIsDisplayed()
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w320dp-h640dp-xhdpi", fontScale = 2f)
    fun goldenExistingOfflineGroup() {
        val state = existing.copy(
            originals = listOf(StripPhoto(0, "Łodzie na brzegu"), StripPhoto(1, "Stare molo"), StripPhoto(2, "")),
            originalCount = 3,
        )
        rule.setContent {
            WpisnikTheme(dark = true, dynamicColor = false) { Screen(state, field(coast), field(weather)) }
        }
        // Reveal the strip in the vertical form before moving along its horizontal scroll.
        node("composer-fields").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 1600f) }
        rule.captureWindows("composer-existing-offline-pl-large-dark")
        for (i in 0..2) {
            node("original-edit-$i").performScrollTo().assertIsDisplayed().assertTarget48()
            node("original-remove-$i").performScrollTo().assertIsDisplayed().assertTarget48()
        }
        rule.captureWindows("composer-existing-offline-pl-large-dark-end")
    }

    @Test fun goldenExistingFieldsDark() = rule.shot("composer-existing-fields-dark", dark = true) {
        Screen(existing.copy(fieldsOpen = true), field(coast), field(weather), field("A walk by the sea."))
    }

    @Test fun goldenExistingRaw() = rule.shot("composer-existing-raw") {
        Screen(existing, field("Low tide just before six.\n\n<Map place=\"Pier\" />"), field(weather))
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi", fontScale = 2f)
    fun goldenExistingErrorPolishLarge() {
        rule.shot("composer-existing-error-pl-large") {
            Screen(existing.copy(language = "pl", canSend = false, updateIssue = UpdateIssue.AmbiguousTags),
                field("~~~\n#port"), field("Port"))
        }
        rule.target("Aktualizuj").assertIsDisplayed().assertIsNotEnabled()
        rule.onNodeWithText("Zamknij blok kodu lub HTML przed zmianą tagów.").performScrollTo().assertIsDisplayed()
        rule.assertTextsWhole()
    }

    @Test fun existingOpensForReadingAndKeepsTheFolderFixed() {
        val body = field("Low tide")
        setScreen(existing, body, field("Weather at the pier"))
        val folder = rule.onNode(hasContentDescription("Folder: post"))
        folder.assertIsDisplayed().assert(!hasClickAction())
        node("composer-text").assertIsNotFocused().performClick().assertIsFocused().performTextReplacement("High tide")
        assertEquals("High tide", body.text.toString())
        rule.target("Update").assertIsEnabled().performClick()
        assertEquals(listOf("send"), calls)
    }

    @Test fun existingRawSourceHasNoInventedTitleOrDescription() {
        setScreen(existing.copy(hasTitle = false, hasDescription = false, languageShown = false, visibilityShown = false),
            field("<Map />"))
        node("composer-title-line").assertDoesNotExist()
        node("composer-title").assertDoesNotExist()
        node("composer-description").assertDoesNotExist()
        node("composer-text").assertIsDisplayed()
        rule.target("Update").assertIsEnabled()
    }

    @Test fun existingAmbiguousTagsExplainWhyUpdateIsDisabled() {
        val reason = "Close the code or HTML block before editing the tags."
        setScreen(existing.copy(canSend = false, updateIssue = UpdateIssue.AmbiguousTags), field("~~~\n#bay"), field("Pier"))
        rule.onNodeWithText(reason).assertIsDisplayed()
        val update = rule.target("Update").assertIsNotEnabled()
        assertEquals(reason, update.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
    }

    @Test fun existingDescriptionOpensEvenWhenThePhotoIsOffline() {
        val offline = existing.copy(originals = listOf(StripPhoto(0, "Fishing boats")), originalCount = 1)
        setScreen(offline, field("Low tide"), field("Weather at the pier"))
        rule.onNodeWithText("Fishing boats", useUnmergedTree = true).assertIsDisplayed()
        node("original-edit-0").performClick()
        node("photo-description").assertIsFocused().performTextReplacement("A wooden boat")
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        rule.waitForIdle()
        node("photo-description").assertDoesNotExist()
        assertEquals(listOf("original:0:A wooden boat"), calls)
    }

    @Test fun dismissingTheDescriptionSheetKeepsTheWords() {
        setScreen(pictured, field(FERRY))
        node("photo-edit-0").performClick()
        node("photo-description").assertIsFocused().performTextReplacement("Green hills")
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        rule.waitForIdle()
        node("photo-description").assertDoesNotExist()
        assertEquals(listOf("describe:0:Green hills"), calls)
    }

    @Test fun undoKeepsTheRestoredFirstPhotoVisible() {
        val full = pictured.copy(photos = List(10) { photos[it % photos.size] })
        var state by mutableStateOf(full)
        val body = field(FERRY)
        rule.setContent { WpisnikTheme { Screen(state, body) } }
        node("photo-remove-0").performClick()
        rule.runOnIdle { state = full.copy(photos = full.photos.drop(1), removalId = 1) }
        rule.target("Undo").performClick()
        rule.runOnIdle { state = full }
        node("photo-edit-0").assertIsDisplayed()
        assertEquals(listOf("remove:0", "undo"), calls)
    }

    @Test fun unusedPhotoNoticeIsRevealedAfterALongPostWithoutMovingTheCursor() {
        val body = TextFieldState("From the shore\n".repeat(90), TextRange(1))
        val target = PhotoTarget(MediaRule("public/media", "/media", "slug-n"), "ferry-1.webp")
        var state by mutableStateOf(pictured.copy(photos = listOf(photos.first().copy(placement = target))))
        rule.setContent { WpisnikTheme { Screen(state, body) } }
        rule.runOnIdle { state = state.copy(unusedPhotos = setOf(0)) }
        node("photo-unused-0").assertIsDisplayed()
        assertEquals(TextRange(1), body.selection)
    }

    @Test fun disabledControlsSayWhichPhotoIsMissing() {
        setScreen(pictured.copy(missingPhoto = 1, canSend = false), field(FERRY))
        for (tag in listOf("composer-send", "composer-add-photo")) {
            assertEquals("Photo 2 is no longer on this phone.",
                node(tag).assertIsNotEnabled().fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        }
    }

    @Test fun attachingToALongPostShowsTheResultWithoutMovingTheInsertionPoint() {
        val body = TextFieldState("From the shore\n".repeat(90), TextRange(1))
        var state by mutableStateOf(writing.copy(suggestions = emptyList()))
        rule.setContent { WpisnikTheme { Screen(state, body) } }
        rule.runOnIdle { state = pictured.copy(photos = photos.take(1)) }
        node("photo-edit-0").assertIsDisplayed()
        assertEquals(TextRange(1), body.selection)
        rule.runOnIdle { state = state.copy(photoIssue = PhotoIssue.Read) }
        rule.target("Choose photos").assertIsDisplayed()
        assertEquals(TextRange(1), body.selection)
    }

    @Test fun goldenPhotoSources() {
        setScreen(base, field())
        rule.target("Add photos").assertTarget48().performClick()
        rule.target("Choose photos").assertTarget48().assertIsDisplayed()
        rule.target("Take photo").assertTarget48().assertIsDisplayed()
        rule.captureWindows("composer-photo-sources")
        rule.target("Take photo").performClick()
        assertEquals(listOf("camera"), calls)
    }

    @Test fun goldenPhotoStrip() {
        setScreen(pictured, field(FERRY))
        node("photo-edit-0").assertTarget48().assertIsDisplayed()
        rule.captureWindows("composer-photos")
        node("photo-remove-3").performScrollTo().assertTarget48().performClick()
        assertEquals(listOf("remove:3"), calls)
    }

    @Test fun goldenPhotoPlaced() {
        val target = PhotoTarget(MediaRule("public/media", "/media", "slug-n"), "ferry-1.webp")
        val placed = photos.first().copy(placement = target)
        val state = pictured.copy(photos = listOf(placed, photos[1]), language = "en", autoTitle = "The ferry came in")
        val words = "The ferry came in.\n\n![Green hills above the bay](/media/ferry-1.webp)"
        val body = field(words)
        rule.shot("composer-photo-placed") { Screen(state, body) }
        node("photo-edit-0").assertDoesNotExist()
        node("photo-edit-1").assertIsDisplayed()
        assertEquals(words, body.text.toString())
    }

    @Test fun goldenPhotoLimit() {
        val state = pictured.copy(photos = List(10) { photos[it % photos.size] }, photoIssue = PhotoIssue.Limit, photoLimit = 10)
        val body = field(FERRY)
        rule.shot("composer-photo-limit") { Screen(state, body) }
        rule.onNodeWithText("A post can have up to 10 photos.").assertIsDisplayed()
        node("photo-remove-9").performScrollTo().assertTarget48().assertIsDisplayed()
    }

    @Test fun aFullStripLoadsOnlyThePhotosItHasShown() {
        val loaded = mutableSetOf<String>()
        val full = pictured.copy(photos = List(50) { photos[0].copy(sha256 = "%064x".format(it)) })
        rule.setContent {
            WpisnikTheme { PhotoStrip(full, true, PictureDrag(LocalDensity.current) { _, _ -> }, PhotoActions(), { photo, _ -> loaded += photo.sha256 }, { OriginalImage.Loading }) }
        }
        rule.waitForIdle()
        assertTrue("$loaded", loaded.size in 4..6)
        node("photo-edit-49").performScrollTo()
        rule.waitForIdle()
        assertTrue(full.photos.last().sha256 in loaded)
    }

    @Test fun tappingAPhotoOpensItsDescription() {
        setScreen(pictured, field(FERRY))
        node("photo-edit-0").performClick()
        node("photo-description").assertIsDisplayed()
        rule.target("Done").performClick()
        assertEquals(listOf("describe:0:Green hills above the bay"), calls)
    }

    @Test fun goldenPhotoDescriptionDark() {
        rule.setContent { WpisnikTheme(dark = true, dynamicColor = false) { Screen(pictured, field(FERRY)) } }
        // Capture the sheet without the transient touch ripple on the thumbnail behind it.
        node("photo-edit-0").performSemanticsAction(SemanticsActions.OnClick)
        node("photo-description").assertIsDisplayed()
        rule.captureWindows("composer-photo-description-dark")
        node("photo-description").performTextReplacement("Green hills")
        rule.target("Place in text here").performScrollTo().performClick()
        assertEquals(listOf("place:0:Green hills"), calls)
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi", fontScale = 2f)
    fun goldenPhotoDescriptionPolishLarge() {
        val caption = "Zielone wzgórza nad zatoką"
        setScreen(polish.copy(photos = listOf(photos.first().copy(description = caption))), field("Prom."))
        node("photo-edit-0").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        node("photo-description").assertIsDisplayed()
        rule.captureWindows("composer-photo-description-pl-large")
        rule.target("Wstaw tutaj w tekście").performScrollTo().assertTarget48().assertIsDisplayed()
        rule.target("Gotowe").performScrollTo().assertTarget48().performClick()
        assertEquals(listOf("describe:0:$caption"), calls)
    }

    @Test fun goldenTakenPhoto() = takenPhoto(pictured, "composer-photo-taken")

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenTakenPhotoPolish() = takenPhoto(polish, "composer-photo-taken-pl")

    private fun takenPhoto(draft: ComposerState, image: String) {
        val target = PhotoTarget(MediaRule("public/media", "/media", "slug-n"), "ferry-1.webp")
        val photo = photos.first().copy(placement = target)
        val state = draft.copy(photos = listOf(photo), takenPhoto = target.name, canSend = false)
        val body = field(FERRY + "\n\n![Green hills](/media/ferry-1.webp)")
        rule.shot(image) { Screen(state, body) }
        val reason = node("composer-send").assertIsNotEnabled().fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.StateDescription)
        check(reason != null && target.name in reason)
        rule.onNodeWithText(reason).assertIsDisplayed()
    }

    @Test fun goldenUnusedPhotoCanBeRemovedExplicitly() {
        unusedPhoto(pictured, "composer-photo-unused", "Remove photo 1")
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenUnusedPhotoPolish() {
        unusedPhoto(polish, "composer-photo-unused-pl", "Usuń zdjęcie 1")
    }

    private fun unusedPhoto(draft: ComposerState, image: String, remove: String) {
        val target = PhotoTarget(MediaRule("public/media", "/media", "slug-n"), "ferry-1.webp")
        val placed = photos.first().copy(placement = target)
        val state = draft.copy(photos = listOf(placed, photos[1]), unusedPhotos = setOf(0))
        val body = field(FERRY)
        rule.shot(image) { Screen(state, body) }
        node("photo-return-0").assertTarget48().assertIsDisplayed()
        rule.target(remove).assertTarget48().assertIsDisplayed().performClick()
        assertEquals(listOf("remove:0"), calls)
        assertEquals(FERRY, body.text.toString())
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPhotoStripPolish() {
        setScreen(polish.copy(photos = photos), field(FERRY))
        node("photo-edit-0").assertIsDisplayed()
        rule.captureWindows("composer-photos-pl")
        rule.target("Usuń zdjęcie 2").assertTarget48().performClick()
        assertEquals(listOf("remove:1"), calls)
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPhotoSourcesPolish() {
        setScreen(polish, field(FERRY))
        rule.target("Dodaj zdjęcia").performSemanticsAction(SemanticsActions.OnClick)
        rule.target("Wybierz zdjęcia").assertTarget48().assertIsDisplayed()
        rule.target("Zrób zdjęcie").assertTarget48().assertIsDisplayed()
        rule.captureWindows("composer-photo-sources-pl")
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPhotoFailurePolish() {
        setScreen(polish.copy(photos = photos, photoIssue = PhotoIssue.Read), field(FERRY))
        rule.onNodeWithText("Nie udało się dodać zdjęć. Wybierz inne.").assertIsDisplayed()
        rule.target("Wybierz zdjęcia").assertIsDisplayed()
        rule.captureWindows("composer-photo-failed-pl")
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPhotoLimitPolish() {
        val full = polish.copy(photos = List(10) { photos[it % photos.size] }, photoIssue = PhotoIssue.Limit, photoLimit = 10)
        val body = field(FERRY)
        rule.shot("composer-photo-limit-pl") { Screen(full, body) }
        rule.onNodeWithText("Do wpisu możesz dodać do 10 zdjęć.").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPhotoFolderPolish() {
        setScreen(polish.copy(photoIssue = PhotoIssue.Folder), field(FERRY))
        rule.onNodeWithText("Najpierw wybierz miejsce na zdjęcia.").assertIsDisplayed()
        rule.captureWindows("composer-photo-folder-pl")
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPhotoRemovedPolish() {
        setScreen(polish.copy(photos = photos, removalId = 1), field(FERRY))
        rule.target("Cofnij").assertIsDisplayed()
        rule.captureWindows("composer-photo-removed-pl")
        rule.target("Cofnij").performClick()
        assertEquals(listOf("undo"), calls)
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPhotoMissingPolish() {
        setScreen(polish.copy(photos = photos, missingPhoto = 1, canSend = false), field(FERRY))
        rule.onNodeWithText("Na tym telefonie nie ma już zdjęcia nr 2.").assertIsDisplayed()
        rule.target("Usuń zdjęcie 3").assertIsDisplayed()
        rule.onNode(hasContentDescription("Usuń zdjęcie 2")).assertDoesNotExist()
        rule.captureWindows("composer-photo-missing-pl")
    }

    @Test fun goldenPhotoRemoved() {
        setScreen(pictured.copy(removalId = 1), field(FERRY))
        rule.target("Undo").assertIsDisplayed()
        rule.captureWindows("composer-photo-removed")
        rule.target("Undo").performClick()
        assertEquals(listOf("undo"), calls)
    }

    @Test fun goldenPhotoMissing() {
        setScreen(pictured.copy(missingPhoto = 1, canSend = false), field(FERRY))
        rule.onNodeWithText("Photo 2 is no longer on this phone.").assertIsDisplayed()
        rule.target("Add photos").assertIsNotEnabled()
        node("composer-send").assertIsNotEnabled()
        rule.captureWindows("composer-photo-missing")
        node("photo-forget-1").assertTarget48().performClick()
        assertEquals(listOf("remove:1"), calls)
    }

    @Test fun goldenPhotoFailure() {
        setScreen(pictured.copy(photoIssue = PhotoIssue.Read), field(FERRY))
        rule.onNodeWithText("Could not add the photos. Try another selection.").assertIsDisplayed()
        rule.target("Choose photos").assertIsDisplayed()
        rule.captureWindows("composer-photo-failed")
        rule.target("Choose photos").performClick()
        assertEquals(listOf("choose"), calls)
    }

    @Test fun goldenPartialPick() {
        val issue = PhotoIssue.Skipped(mapOf(2 to PhotoFailure.Read), 3)
        setScreen(pictured.copy(photos = photos.take(2), photoIssue = issue), field(FERRY))
        rule.onNodeWithText("Could not read item 2 of 3 from the photo picker.").assertIsDisplayed()
        rule.captureWindows("composer-photo-selection")
        rule.target("Dismiss notice").assertIsDisplayed().assertTarget48().performClick()
        node("photo-edit-1").assertIsDisplayed()
    }

    @Test fun oversizedSelectionShowsTheRemainingCapacity() {
        setScreen(pictured.copy(photoIssue = PhotoIssue.Limit, photoLimit = 10), field(FERRY))
        rule.onNodeWithText("You can still add 6 of 10 photos.").assertIsDisplayed()
    }

    @Test fun goldenPhotoImporting() {
        rule.shot("composer-photo-importing", atMillis = 3000L) {
            Screen(pictured.copy(importing = true, canSend = false), field(FERRY))
        }
        node("composer-send").assertIsNotEnabled()
        rule.target("Add photos").assertIsNotEnabled()
    }

    @Test fun goldenPhotoFolder() {
        setScreen(base.copy(photoIssue = PhotoIssue.Folder), field())
        rule.onNodeWithText("Choose where photos go first.").assertIsDisplayed()
        rule.target("Where posts go").assertIsDisplayed()
        rule.captureWindows("composer-photo-folder")
        rule.target("Where posts go").performClick()
        assertEquals(listOf("folders"), calls)
    }

    @Test fun goldenRequiredField() {
        rule.shot("composer-title-required") {
            Screen(base.copy(fieldsOpen = true, errors = mapOf(ComposerField.Title to FieldError.Required)), field("Ferry."))
        }
    }

    @Test fun goldenLanguageMenu() {
        setScreen(base, field())
        rule.target("Language: EN").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNode(isPopup()).assertIsDisplayed()
        rule.captureWindows("composer-language-menu")
    }

    // ---- Writing and fields (look-composer.html) ----

    @Test fun goldenEmpty() = rule.shot("composer-empty") { Screen(base, field()) }

    private val map = "Low tide **just before six**.\n\n[See the map](https://example.org/pier)\n\n#sea"
    private val harbour = "Odpływ **przed szóstą**.\n\n[Zobacz mapę](https://example.org/pier)\n\n#morze"

    @Test fun goldenFormattingBold() {
        rule.shot("composer-formatted") {
            Screen(base.copy(formatted = true, canSend = true, autoTitle = "Low tide just before six."),
                TextFieldState(map, TextRange(map.indexOf("six") + 3)))
        }
        assertTrue(rule.target("Bold").fetchSemanticsNode().config[SemanticsProperties.Selected])
        assertTrue(rule.target("Formatting").fetchSemanticsNode().config[SemanticsProperties.Selected])
        for (command in listOf("Bold", "Italic", "Heading", "Link", "List", "Quote")) {
            rule.target(command).assertIsDisplayed().assertTarget48()
        }
        rule.assertTextsWhole()
    }

    @Test fun goldenFormattingLinkDark() {
        rule.shot("composer-formatted-link-dark", dark = true) {
            Screen(base.copy(formatted = true, canSend = true), TextFieldState(map, TextRange(map.indexOf("map"))), field("At the pier"))
        }
        assertTrue(rule.target("Link").assertIsEnabled().fetchSemanticsNode().config[SemanticsProperties.Selected])
        node("composer-send").assertIsDisplayed()
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w320dp-h640dp-xhdpi", fontScale = 2f)
    fun goldenFormattingLargePolish() {
        val raw = "## Przy pomoście\n\n$harbour"
        rule.shot("composer-formatted-pl-large") {
            Screen(polish.copy(formatted = true, autoTitle = "Przy pomoście"),
                TextFieldState(raw, TextRange(raw.indexOf("\n\n#morze"), raw.indexOf("Odpływ"))))
        }
        for (command in listOf("Pogrubienie", "Kursywa", "Nagłówek", "Odnośnik", "Lista", "Cytat")) {
            rule.target(command).assertIsDisplayed().assertTarget48()
        }
        node("composer-add-photo").assertIsDisplayed()
        node("composer-send").assertIsDisplayed()
        rule.assertTextsWhole(Preview(hasText("Przy pomoście") and hasAnyAncestor(hasTestTag("composer-title-line")),
            "Przy pomoście", lines = 1))
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenFormattingUpdatePolish() {
        rule.shot("composer-formatted-update-pl-dark", dark = true) {
            Screen(existing.copy(language = "pl", formatted = true), field(harbour), field("Na przystani"))
        }
        rule.target("Aktualizuj").assertIsDisplayed()
        rule.assertTextsWhole()
    }

    @Test fun goldenFormattingWithPhotos() {
        rule.shot("composer-formatted-photos") {
            Screen(pictured.copy(formatted = true, dueAt = friday.plusDays(1).toOffsetDateTime()), field(harbour))
        }
        node("composer-send").assertIsDisplayed()
        rule.assertTextsWhole()
    }

    @Test fun formattingRequiresTheBodyToHaveFocusEvenAfterOpeningAnExistingPost() {
        val body = field("A last paragraph")
        setScreen(existing.copy(formatted = true, fieldsOpen = true), body, field("A post"))
        for (command in listOf("List", "Heading", "Quote")) rule.target(command).assertIsNotEnabled()
        for (tag in listOf("composer-title", "composer-description")) {
            focus("composer-text")
            rule.target("Heading").assertIsEnabled()
            focus(tag)
            rule.target("Heading").assertIsNotEnabled()
        }
        assertEquals("A last paragraph", body.text.toString())
    }

    @Test fun formattingDoesNotPromiseToStyleTwoParagraphsOrBreakInlineCode() {
        val raw = "First\n\nSecond with `code`"
        val body = field(raw)
        setScreen(base.copy(formatted = true), body)
        focus("composer-text")
        rule.runOnIdle { body.edit { selection = TextRange(0, raw.length) } }
        for (name in listOf("Bold", "Italic", "Link")) rule.target(name).assertIsNotEnabled()
        rule.target("Quote").assertIsEnabled()
        rule.runOnIdle { body.edit { selection = TextRange(raw.indexOf("code") + 1) } }
        for (name in listOf("Bold", "Italic", "Link", "Heading", "List", "Quote")) {
            rule.target(name).assertIsNotEnabled()
        }
        rule.runOnIdle { body.edit { selection = TextRange(5, 0) } }
        for (name in listOf("Bold", "Italic", "Link")) rule.target(name).assertIsEnabled()
    }

    @Test fun formattingTheBodyWithHardwareFocusOnTheCommand() {
        val vm = model(io = Dispatchers.Unconfined)
        setModel(vm)
        await("loaded") { vm.state.value.loaded }
        focus("composer-text")
        node("composer-text").performTextInput("At the pier")
        node("composer-format").performClick()
        val heading = rule.target("Heading")
        heading.assertIsEnabled()
        rule.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
        heading.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        heading.assertIsFocused().assertIsEnabled()
        key(KeyEvent.KEYCODE_ENTER)
        expectText("heading from the keyboard", vm.text, "## At the pier")
    }

    @Test fun formattingRefusalExplainsHowToChangeTheSelection() {
        val vm = model(io = Dispatchers.Unconfined)
        setModel(vm)
        await("loaded") { vm.state.value.loaded }
        node("composer-text").performTextInput("one **two**")
        node("composer-format").performClick()
        rule.runOnIdle { vm.text.edit { selection = TextRange(0, 8) } }
        rule.target("Bold").assertIsEnabled().performClick()
        rule.onNodeWithText("Choose a different selection to apply this formatting.").assertIsDisplayed()
        expectText("do not split a pair of stars", vm.text, "one **two**")
    }

    @Test fun formattingExplainsTheIdleToolbarAndHidesInactiveStyleSelection() {
        setScreen(existing.copy(formatted = true), TextFieldState("**pier**", TextRange(3)))
        val bold = rule.target("Bold").assertIsNotEnabled().fetchSemanticsNode().config
        assertEquals("Tap the post text to start formatting.", bold.getOrNull(SemanticsProperties.StateDescription))
        assertFalse(bold[SemanticsProperties.Selected])
        focus("composer-text")
        assertTrue(rule.target("Bold").assertIsEnabled().fetchSemanticsNode().config[SemanticsProperties.Selected])
    }

    @Test fun formattingDisablesQuoteWhenItWouldSplitAnItem() {
        val raw = "- one\n\n  first\n\n  last"
        val body = TextFieldState(raw, TextRange(raw.indexOf("first"), raw.length))
        setScreen(base.copy(formatted = true), body)
        rule.target("Quote").assertIsNotEnabled()
    }

    private fun assertWholeEditingLine(scroll: Boolean = true) {
        val text = node("composer-text")
        if (scroll) text.performScrollTo()
        text.assertIsDisplayed()
        val line = text.textLayout()
        val area = bounds(node("composer-fields"))
        val top = text.fetchSemanticsNode().positionInRoot.y + dp(14f) + line.getLineTop(0)
        val bottom = top + line.getLineBottom(0) - line.getLineTop(0)
        assertTrue("line $top..$bottom in $area", top >= area.top - 1f && bottom <= area.bottom + 1f)
    }

    @Test @Config(qualifiers = "w814dp-h160dp-land-xhdpi")
    fun goldenFormattingWithLandscapeKeyboard() {
        rule.shot("composer-formatted-short-land") {
            Screen(base.copy(formatted = true, canSend = true, autoTitle = "See the map"),
                TextFieldState("[See the map](https://example.org/pier)", TextRange(6)))
        }
        assertWholeEditingLine(scroll = false)
    }

    // On the landscape phone the keyboard and status bar left 422 px at 420 dpi.
    @Test @Config(qualifiers = "w814dp-h160dp-land-xhdpi")
    fun formattingAboveLandscapeKeyboardKeepsThePostAndActionsVisible() {
        setScreen(base.copy(formatted = true, canSend = true, autoTitle = "W"), field("[W](b)"))
        assertWholeEditingLine(scroll = false)
        for (name in listOf("Bold", "Italic", "Heading", "Link", "List", "Quote")) {
            rule.target(name).assertTarget48().assertIsDisplayed()
        }
        node("composer-send").assertIsDisplayed()
        node("composer-add-photo").assertIsDisplayed()
        node("composer-format").assertIsDisplayed()
        node("composer-header").performScrollTo().assertIsDisplayed()
        rule.target("Close").assertIsDisplayed()
        assertWholeEditingLine()
    }

    @Test @Config(qualifiers = "w814dp-h160dp-land-xhdpi")
    fun formattingKeepsSelectionOnATapBesideTheMenus() {
        val selection = TextRange(0, 3)
        val post = TextFieldState("Sea and sky", selection)
        setScreen(base.copy(formatted = true), post)
        node("composer-header").performScrollTo()
        node("composer-header").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(width - 1f, height / 2f))
        }
        rule.runOnIdle { assertEquals(selection, post.selection) }
    }

    @Test @Config(qualifiers = "w600dp-h160dp-land-xhdpi")
    fun formattingCompactSendFitsAtTheNarrowestWidth() {
        setScreen(base.copy(formatted = true, canSend = true), field("Sea"))
        val send = node("composer-send")
        val item = send.fetchSemanticsNode()
        assertTrue(item.positionInRoot.x + item.size.width <= bounds(rule.onRoot()).right)
        assertWholeEditingLine(scroll = false)
    }

    @Test @Config(qualifiers = "pl-w600dp-h160dp-land-xhdpi", fontScale = 2f)
    fun formattingCompactPolishSendLaterCanScrollFullyIntoView() {
        setScreen(polish.copy(formatted = true, dueAt = friday.plusDays(1).toOffsetDateTime()), field("Prom"))
        val send = node("composer-send")
        send.performScrollTo().assertIsDisplayed()
        val item = send.fetchSemanticsNode()
        val window = bounds(rule.onRoot())
        assertTrue(item.positionInRoot.x + item.size.width <= window.right + 1f)
        assertTrue(item.positionInRoot.x >= window.left - 1f)
        assertWholeEditingLine(scroll = false)
        node("composer-bottom").performTouchInput { swipeRight() }
        rule.target("Pogrubienie").assertTarget48().assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w814dp-h160dp-land-xhdpi", fontScale = 2f)
    fun formattingCompactSuggestionsStayVisibleAtLargeText() = showSuggestionsAndReturn()

    @Test @Config(qualifiers = "pl-w600dp-h160dp-land-xhdpi", fontScale = 2f)
    fun formattingCompactSuggestionsReturnToCloseAtTheNarrowestWidth() = showSuggestionsAndReturn()

    private fun showSuggestionsAndReturn() {
        val state = polish.copy(formatted = true, dueAt = friday.plusDays(1).toOffsetDateTime())
        var tags by mutableStateOf(emptyList<String>())
        val post = field("#pr")
        rule.setContent {
            WpisnikTheme(dark = false, dynamicColor = false) { Screen(state.copy(suggestions = tags), post) }
        }
        rule.runOnIdle { tags = listOf("prom", "przystan") }
        rule.onNodeWithText("#prom").assertIsDisplayed()
        assertWholeEditingLine(scroll = false)
        rule.runOnIdle { tags = emptyList() }
        node("composer-header").assertIsDisplayed()
        rule.target("Zamknij").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w814dp-h160dp-land-xhdpi", fontScale = 2f)
    fun formattingCompactExpiredTimeLeavesRoomForThePost() {
        setScreen(polish.copy(formatted = true, dueAt = friday.minusMinutes(1).toOffsetDateTime()), field("Prom"))
        assertWholeEditingLine(scroll = false)
        node("composer-send").assertIsNotEnabled()
    }

    private fun menuWhenKeyboardCloses(name: String) {
        var available by mutableStateOf(160.dp)
        val post = field("At the pier")
        rule.setContent {
            WpisnikTheme(dark = false, dynamicColor = false) {
                Box(Modifier.height(available)) { Screen(base.copy(formatted = true), post) }
            }
        }
        node("composer-header").performScrollTo()
        rule.target(name).performSemanticsAction(SemanticsActions.OnClick)
        rule.onNode(isPopup()).assertIsDisplayed()
        rule.runOnIdle { available = 360.dp }
        rule.onNode(isPopup()).assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w814dp-h360dp-land-xhdpi")
    fun formattingKeepsFolderMenuWhenKeyboardCloses() = menuWhenKeyboardCloses("Folder: post")

    @Test @Config(qualifiers = "w814dp-h360dp-land-xhdpi")
    fun formattingKeepsLanguageMenuWhenKeyboardCloses() = menuWhenKeyboardCloses("Language: EN")

    @Test @Config(qualifiers = "w814dp-h360dp-land-xhdpi")
    fun formattingKeepsVisibilityMenuWhenKeyboardCloses() = menuWhenKeyboardCloses("Visibility: Public")

    @Test @Config(qualifiers = "w814dp-h160dp-land-xhdpi")
    fun formattingWithTimeAndSuggestionsAboveTheKeyboard() {
        setScreen(writing.copy(formatted = true, dueAt = friday.plusDays(1).toOffsetDateTime()), field("#pr"))
        assertWholeEditingLine(scroll = false)
        rule.target("Remove time").assertTarget48().assertIsDisplayed()
        node("composer-suggestions").assertIsDisplayed()
        node("composer-send").assertIsDisplayed()
        rule.target("Bold").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w814dp-h188dp-land-xhdpi", fontScale = 2f)
    fun goldenFormattingWithPolishTimeAndLargeTextInLandscape() {
        rule.shot("composer-formatted-short-time-pl") {
            Screen(polish.copy(formatted = true, dueAt = friday.plusDays(1).toOffsetDateTime()), field("Prom"))
        }
        assertWholeEditingLine(scroll = false)
        rule.target("Usuń godzinę").performScrollTo().assertTarget48().assertIsDisplayed()
        node("composer-send").performScrollTo().assertIsDisplayed()
        rule.target("Pogrubienie").performScrollTo().assertIsDisplayed()
    }

    // Available height with the keyboard taking the bottom of a landscape window.
    @Test @Config(qualifiers = "w760dp-h224dp-land-xhdpi")
    fun formattingInShortLandscapeKeepsOneLineAboveTheCommands() {
        setScreen(base.copy(formatted = true), field("At the pier"))
        assertWholeEditingLine()
        rule.target("Heading").assertIsEnabled().assertIsDisplayed()
        node("composer-send").assertIsDisplayed()
    }

    @Test fun formattingIsVisibleButDisabledForMdx() {
        setScreen(existing.copy(formattingAvailable = false), field("Hello"))
        val button = node("composer-format").assertIsDisplayed().assertIsNotEnabled()
        assertEquals("Formatting is unavailable for MDX posts.",
            button.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        node("format-controls").assertDoesNotExist()
    }

    @Test fun formattingAppliesToTheCurrentWordButNotToAStaleComposition() {
        val vm = model(io = Dispatchers.Unconfined)
        setModel(vm)
        await("loaded") { vm.state.value.loaded }
        focus("composer-text")
        node("composer-text").performTextInput("At the pier")
        node("composer-format").performClick()
        rule.target("Heading").assertIsEnabled()
        focus("composer-text")
        val before = FormatTarget(vm.text)
        val input = checkNotNull(view.onCreateInputConnection(EditorInfo()))
        rule.runOnIdle {
            assertEquals("At the pier", input.getTextBeforeCursor(11, 0).toString())
            assertTrue(input.setComposingRegion(7, 11))
        }
        assertEquals(TextRange(7, 11), vm.text.composition)
        rule.runOnIdle { vm.format(Format.Heading, before) }
        expectText("stale tap", vm.text, "At the pier")
        assertEquals(TextRange(7, 11), vm.text.composition)
        rule.target("Heading").assertIsEnabled().performClick()
        expectText("current tap", vm.text, "## At the pier")
        assertEquals(null, vm.text.composition)
        val after = checkNotNull(view.onCreateInputConnection(EditorInfo()))
        rule.runOnIdle { after.commitText(" today", 1) }
        expectText("typing after formatting", vm.text, "## At the pier today")
    }

    @Test fun formattingAcceptsOnlyTheCurrentComposingRange() {
        val body = field("At the pier")
        setScreen(base.copy(formatted = true), body)
        focus("composer-text")
        val input = checkNotNull(view.onCreateInputConnection(EditorInfo()))
        val stale = FormatTarget(body)
        rule.runOnIdle { input.setComposingRegion(7, 11) }
        val fresh = FormatTarget(body)
        assertEquals(TextRange(7, 11), body.composition)
        assertFalse(stale.current(body))
        assertTrue(fresh.current(body))
        rule.target("Heading").assertIsEnabled()
        rule.runOnIdle { input.setComposingRegion(3, 6) }
        assertFalse(fresh.current(body))
    }

    @Test fun formattingShowsWhyACommandCannotBeUsedInAnEmptyLineOrCodeBlock() {
        val body = field()
        setScreen(base.copy(formatted = true), body)
        rule.target("Bold").assertIsNotEnabled()
        assertEquals("Select a word or start typing first.",
            rule.target("Bold").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        rule.target("Italic").assertIsEnabled()
        node("composer-text").performTextInput("Sea")
        rule.target("Bold").assertIsEnabled()
        node("composer-text").performTextReplacement("~~~\ncode\n~~~")
        for (command in listOf("Bold", "Italic", "Link", "Heading", "List", "Quote")) {
            rule.target(command).assertIsNotEnabled()
        }
        assertEquals("Formatting is unavailable in this block.",
            rule.target("Bold").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
    }

    @Test fun formattingClipboardAndArrowKeysUseTheMarkdownSource() {
        val raw = "A **wave** before noon."
        val body = field(raw)
        setScreen(base.copy(formatted = true), body)
        focus("composer-text")
        rule.runOnIdle { body.edit { selection = TextRange(2, 10) } }
        key(KeyEvent.KEYCODE_C, CTRL)
        rule.runOnIdle { body.edit { selection = TextRange(raw.length) } }
        key(KeyEvent.KEYCODE_V, CTRL)
        expectText("copy the delimiters too", body, "$raw**wave**")
        for (i in 1..8) {
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            assertEquals(TextRange(raw.length + 8 - i), body.selection)
        }
        key(KeyEvent.KEYCODE_DPAD_RIGHT, SHIFT)
        assertEquals(TextRange(raw.length, raw.length + 1), body.selection)
    }

    @Test fun goldenWriting() = rule.shot("composer-writing") { Screen(writing, field(WRITING)) }

    @Test fun goldenShareChoice() {
        val body = field(FOG)
        rule.windowShot("composer-share-choice", hasText("Open shared post?")) {
            Screen(fogState, body)
            SharePrompt(keep = { calls += "keep" }, open = { calls += "open" })
        }
        rule.target("Keep writing").assertTarget48().assertIsDisplayed()
        rule.target("Open").assertTarget48().performClick()
        assertEquals(listOf("open"), calls)
        assertEquals(FOG, body.text.toString())
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi", fontScale = 2f)
    fun goldenShareChoicePolishLarge() {
        val body = field(FERRY)
        rule.windowShot("composer-share-choice-pl-large", hasText("Otworzyć wpis z innej aplikacji?"), dark = true) {
            Screen(polish, body)
            SharePrompt(keep = { calls += "keep" }, open = { calls += "open" })
        }
        rule.target("Otwórz").performScrollTo().assertTarget48().assertIsDisplayed()
        rule.target("Pisz dalej").performScrollTo().assertTarget48().performClick()
        assertEquals(listOf("keep"), calls)
    }

    @Test fun goldenShareWithCaption() {
        val body = field("Last ferry.")
        val state = pictured.copy(autoTitle = "Last ferry", language = "en", photos = photos.take(2))
        rule.shot("composer-share-open") { Screen(state, body) }
        node("photo-edit-1").assertIsDisplayed()
        assertEquals("Last ferry.", body.text.toString())
    }

    @Test fun goldenCopyingSharedPhotosKeepsTheDraftInView() {
        val body = field(FOG)
        rule.shot("composer-share-copying") {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                Screen(fogState, body)
                ShareProgress()
            }
        }
        rule.onNodeWithText("Saving the shared post...").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi", fontScale = 2f)
    fun goldenShareDeniedPolishLarge() {
        val body = field("Prom.")
        rule.shot("composer-share-denied-pl-large", atMillis = 500) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                Screen(polish, body)
                ShareFailure(Unit, ShareProblem.Access) {}
            }
        }
        rule.onNodeWithText("Brak dostępu do zdjęcia. Udostępnij wpis ponownie.").assertIsDisplayed()
    }

    @Test fun goldenShareFailure() {
        val body = field(FOG)
        rule.shot("composer-share-failed", atMillis = 500) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                Screen(fogState, body)
                ShareFailure(Unit) {}
            }
        }
        rule.onNodeWithText("Could not open the shared post.").assertIsDisplayed()
    }

    @Test fun goldenWritingDark() = rule.shot("composer-writing-dark", dark = true) {
        Screen(writing.copy(suggestions = emptyList()), field("$FERRY\n\n#podroz #wybrzeze #prom"))
    }

    @Test fun goldenFolderMenu() {
        setScreen(fogState, field(FOG))
        rule.target("Folder: post").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText(NOTES).assertIsDisplayed()
        rule.captureWindows("composer-folder-menu")
    }

    @Test fun goldenFieldsOpen() = rule.shot("composer-fields-open") { FieldsOpenScreen() }

    @Test fun goldenDraft() = rule.shot("composer-draft") { DraftScreen() }

    @Test fun goldenVisibilityMenu() {
        setScreen(visibilityMenuState, field(FOG))
        rule.target("Visibility: Public").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("A draft would be published here").assertIsDisplayed()
        rule.captureWindows("composer-visibility-menu")
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPolish() = rule.shot("composer-pl") { Screen(polish, field("$FERRY\n\n#podroz #wybrzeze")) }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPolishLongFolder() = rule.shot("composer-pl-long-folder") {
        Screen(polish.copy(folders = listOf("src/content/mikroblog", "src/content/wpisy"), folder = "src/content/mikroblog"), field("$FERRY\n\n#podroz #wybrzeze"))
    }

    @Test fun goldenAuthorDialog() = rule.windowShot("composer-author-dialog", hasTestTag("author-name")) { AuthorDialogScreen() }

    @Test fun goldenTitleTooLong() = rule.shot("composer-title-too-long") { TitleTooLongScreen() }

    // The font scale is set before the activity exists, so the screen is composed once, at that scale, as on a phone.
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi", fontScale = 2f)
    fun goldenPolishLarge() {
        rule.shot("composer-pl-large") { Screen(polish.copy(draft = true), field(FERRY)) }
        node("composer-text").assertIsFocused()
    }

    @Test @Config(qualifiers = "pl-w360dp-h400dp-xhdpi", fontScale = 2f)
    fun goldenPolishLargeShort() {
        rule.shot("composer-pl-large-short") { Screen(polish.copy(draft = true), field("Prom spóźnił się dwie godziny.")) }
        node("composer-text").assertIsFocused()
    }

    // Send while busy keeps its width and colours: the ring takes the icon's place, or stands over the hidden label.
    @Test fun goldenSending() = rule.shot("composer-sending", atMillis = 3000) {
        Screen(base.copy(autoTitle = FOG_TITLE, busy = Busy.Sending), field(FOG))
    }

    @Test fun goldenSendingDraft() = rule.shot("composer-sending-draft", atMillis = 3000) {
        Screen(base.copy(autoTitle = FOG_TITLE, draft = true, busy = Busy.Sending), field(FOG))
    }

    // ---- The same states in Polish: whole texts and labels. The English pictures show the layout. ----

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishEmpty() {
        rule.show { Screen(base, field()) }
        rule.onNode(hasText("Napisz wpis") and hasAnyAncestor(hasTestTag("composer-text")), useUnmergedTree = true).assertIsDisplayed()
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishWriting() {
        rule.show { Screen(writing, field(WRITING)) }
        node("composer-suggestions").assert(hasContentDescription("Wcześniej używane tagi"))
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishFieldsOpen() {
        rule.show { FieldsOpenScreen() }
        rule.target("Ukryj tytuł i opis").assertTarget48()
        // The automatic description is a preview of the text, cut at its line limit as in English.
        rule.assertTextsWhole(Preview(hasText(TYRE_DESCRIPTION) and hasAnyAncestor(hasTestTag("composer-description")), TYRE_DESCRIPTION, lines = 3))
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishDraft() {
        rule.show { DraftScreen() }
        for (label in listOf("Zamknij", "Folder: post", "Język: EN", "Widoczność: Szkic", "Wyślij jako szkic")) rule.target(label).assertTarget48()
        // The title line shows the typed title in one line, cut with an ellipsis as in English.
        rule.assertTextsWhole(Preview(hasText(PACK_TITLE) and hasAnyAncestor(hasTestTag("composer-title-line")), PACK_TITLE, lines = 1))
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishFolderMenu() {
        setScreen(fogState, field(FOG))
        rule.target("Folder: post").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText(NOTES).assertIsDisplayed()
        val items = rule.onAllNodes(hasClickAction() and hasAnyAncestor(isPopup()))
        assertEquals(2, items.fetchSemanticsNodes().size)
        for (i in 0 until 2) items[i].assertTarget48()
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishVisibilityMenu() {
        setScreen(visibilityMenuState, field(FOG))
        rule.target("Widoczność: Publiczny").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("Szkic zostałby tu opublikowany").assertIsDisplayed()
        val items = rule.onAllNodes(hasClickAction() and hasAnyAncestor(isPopup()))
        assertEquals(2, items.fetchSemanticsNodes().size)
        for (i in 0 until 2) items[i].assertTarget48()
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishAuthorDialog() {
        rule.show { AuthorDialogScreen() }
        rule.assertNamedDialog("Autor")
        rule.assertDialogTitleWhole("Autor")
        assertEquals(320f, rule.assertSharedDialog(colors!!.surfaceContainerLowest), 0.5f)
        rule.onNode(hasText("Każdy wpis jest zapisywany z nazwą autora. Ustaw ją raz.") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        rule.assertInsidePanel("Anuluj")
        rule.assertInsidePanel("Zapisz")
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishTitleTooLong() {
        rule.show { TitleTooLongScreen() }
        rule.onNodeWithText("Twoja strona pozwala na 60 znaków.", useUnmergedTree = true).assertIsDisplayed()
        assertEquals("Tytuł: Twoja strona pozwala na 60 znaków.", rule.target("Wyślij").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishSendFailed() {
        rule.show { SendFailedScreen() }
        rule.onNodeWithText("Nie udało się zapisać wpisu. Spróbuj ponownie.").assertIsDisplayed()
        rule.assertTextsWhole()
    }

    /** [traversalOrderMatchesE2] in Polish: the same order of the same controls, by their Polish names. */
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun traversalOrderMatchesE2Polish() {
        setScreen(writing, field(WRITING))
        val expected = listOf(
            rule.target("Zamknij"), rule.target("Folder: post"), rule.target("Język: PL"), rule.target("Widoczność: Publiczny"),
            node("composer-title-line"), node("composer-text"), rule.target("#prom"), rule.target("#przystan"),
            rule.target("#prowiant"), rule.target("Wyślij"),
        ).map { it.fetchSemanticsNode() }
        assertEquals("Tytuł i opis", expected[4].config[SemanticsActions.OnClick].label)
        assertReadingOrder(expected)
    }

    // ---- Semantics (R8) ----

    /**
     * E.2's reading order: Close, folder, language, visibility, title line, the text, suggestions, Send. Nothing sets a
     * traversal index, no traversal group splits the sequence, and the nodes stand in reading order on the screen (rows
     * top to bottom, left to right within a row), which is the order the accessibility services are given.
     */
    @Test fun traversalOrderMatchesE2() {
        setScreen(writing, field(WRITING))
        val expected = listOf(
            rule.target("Close"), rule.target("Folder: post"), rule.target("Language: PL"), rule.target("Visibility: Public"),
            node("composer-title-line"), node("composer-text"), rule.target("#prom"), rule.target("#przystan"),
            rule.target("#prowiant"), rule.target("Send"),
        ).map { it.fetchSemanticsNode() }
        assertReadingOrder(expected)
    }

    /**
     * [expected] is read in this order: nothing sets a traversal index, no traversal group splits the sequence, and the
     * nodes stand in reading order on the screen (rows top to bottom, left to right within a row).
     */
    private fun assertReadingOrder(expected: List<SemanticsNode>) {
        val all = rule.onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = true).fetchSemanticsNodes()
        for (n in all) assertFalse("node ${n.id} sets a traversal index", SemanticsProperties.TraversalIndex in n.config)
        for (group in all.filter { it.config.getOrNull(SemanticsProperties.IsTraversalGroup) == true }) {
            val inside = expected.indices.filter { i -> generateSequence(expected[i]) { it.parent }.any { it.id == group.id } }
            if (inside.isNotEmpty()) assertEquals("group ${group.id} holds a run of the order", (inside.first()..inside.last()).toList(), inside)
        }
        expected.zipWithNext().forEach { (a, b) ->
            val sameRow = b.boundsInRoot.top < a.boundsInRoot.bottom && a.boundsInRoot.top < b.boundsInRoot.bottom
            assertTrue(
                "${a.boundsInRoot} then ${b.boundsInRoot}",
                if (sameRow) b.boundsInRoot.left >= a.boundsInRoot.right - 0.5f else b.boundsInRoot.top >= a.boundsInRoot.bottom - 0.5f,
            )
        }
    }

    @Test fun titleLineIsOneButtonWithItsState() {
        val title = field()
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG), title = title) } }
        val line = node("composer-title-line")
        val config = line.fetchSemanticsNode().config
        assertEquals(Role.Button, config[SemanticsProperties.Role])
        assertEquals("Title and description", config[SemanticsActions.OnClick].label)
        assertEquals("automatic", config[SemanticsProperties.StateDescription])
        assertEquals(listOf("Title", FOG_TITLE), config[SemanticsProperties.Text].map { it.text })
        rule.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag("composer-title-line")), useUnmergedTree = true).assertCountEquals(0)
        line.assertTarget48().performClick()
        assertEquals(listOf("toggle"), calls)
        // The automatic title is the owner's words, muted, in the system sans of a note.
        val auto = rule.onNode(hasText(FOG_TITLE) and hasAnyAncestor(hasTestTag("composer-title-line")), useUnmergedTree = true)
        assertEquals(FontFamily.SansSerif, auto.textLayout().layoutInput.style.fontFamily)
        assertEquals(16f, auto.textLayout().layoutInput.style.fontSize.value, 0f)
        // With no text yet it says where the title will come from, in the app's voice: sans, bodyMedium, muted.
        rule.runOnIdle { state = base }
        assertEquals(listOf("Title", "From the first sentence"), line.fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text })
        val hint = rule.onNode(hasText("From the first sentence") and hasAnyAncestor(hasTestTag("composer-title-line")), useUnmergedTree = true)
            .textLayout().layoutInput.style
        assertEquals(FontFamily.Default, hint.fontFamily)
        assertEquals(14f, hint.fontSize.value, 0f)
        assertEquals(colors!!.onSurfaceVariant, hint.color)
        // A typed title has no "automatic" state, and its preview is in the text colour.
        rule.runOnIdle { title.edit { append("What I pack") } }
        val typed = line.fetchSemanticsNode().config
        assertNull(typed.getOrNull(SemanticsProperties.StateDescription))
        assertEquals(listOf("Title", "What I pack"), typed[SemanticsProperties.Text].map { it.text })
        val preview = rule.onNode(hasText("What I pack") and hasAnyAncestor(hasTestTag("composer-title-line")), useUnmergedTree = true)
        assertEquals(colors!!.onSurface, preview.textLayout().layoutInput.style.color)
    }

    @Test fun chevronIsFortyEightDpWhenOpen() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        rule.onAllNodes(hasContentDescription("Hide title and description")).assertCountEquals(0)
        rule.runOnIdle { state = state.copy(fieldsOpen = true) }
        rule.target("Hide title and description").assertTarget48().performClick()
        assertEquals(listOf("toggle"), calls)
        // While a block is marked the blocks stay open: no chevron.
        rule.runOnIdle { state = state.copy(errors = mapOf(ComposerField.Description to FieldError.Required)) }
        rule.onAllNodes(hasContentDescription("Hide title and description")).assertCountEquals(0)
    }

    @Test fun everyControlIsFortyEightDp() {
        var state by mutableStateOf(writing)
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(WRITING)) } }
        fun checkAll(): Int {
            val nodes = rule.onAllNodes(hasClickAction()).fetchSemanticsNodes()
            for (i in nodes.indices) {
                val n = rule.onAllNodes(hasClickAction())[i]
                val label = n.fetchSemanticsNode().let { it.config.getOrNull(SemanticsProperties.ContentDescription)
                    ?: it.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text } ?: it.config.getOrNull(SemanticsProperties.EditableText) }
                assertNotNull("node ${n.fetchSemanticsNode().id} has a label", label)
                n.assertTarget48()
            }
            return nodes.size
        }
        // Close, folder, two chips, the title line, the text, three suggestions, Add photos, the clock, formatting and Send.
        assertEquals(13, checkAll())
        rule.runOnIdle { state = writing.copy(suggestions = emptyList(), fieldsOpen = true, draft = true) }
        // Close, folder, two chips, the chevron, title, description, the text, Add photos, the clock, formatting and Send.
        assertEquals(12, checkAll())
        for (menu in listOf("Folder: post", "Language: PL", "Visibility: Draft")) {
            rule.target(menu).performClick()
            val items = rule.onAllNodes(hasClickAction() and hasAnyAncestor(isPopup()))
            val count = items.fetchSemanticsNodes().size
            assertTrue("$menu has items", count >= 2)
            for (i in 0 until count) items[i].assertTarget48()
            items[0].performClick()
        }
    }

    @Test fun bottomRowHoldsAddPhotosClockFormattingAndSend() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE, canSend = true))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        for ((s, label) in listOf(
            state to "Send", state.copy(draft = true) to "Send as draft", state.copy(busy = Busy.Sending) to "Send",
            state.copy(canSend = false) to "Send",
        )) {
            rule.runOnIdle { state = s }
            val inRow = rule.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag("composer-bottom"))).fetchSemanticsNodes()
            assertEquals(4, inRow.size)
            val photo = inRow.single { it.config.getOrNull(SemanticsProperties.TestTag) == "composer-add-photo" }
            assertEquals(listOf("Add photos"), photo.config[SemanticsProperties.ContentDescription])
            val button = inRow.single { it.config.getOrNull(SemanticsProperties.TestTag) == "composer-send" }
            assertEquals(listOf(label), button.config[SemanticsProperties.Text].map { it.text })
            // The row's node is its content, inside the 4 dp padding above and below.
            val row = bounds(node("composer-bottom"))
            val send = button.boundsInRoot
            assertEquals("Add photos has the first 48 dp target", row.left + dp(24f), photo.boundsInRoot.center.x, 1f)
            val clock = inRow.single { it.config.getOrNull(SemanticsProperties.TestTag) == "composer-time" }
            assertEquals(listOf("Send later"), clock.config[SemanticsProperties.ContentDescription])
            assertTrue(photo.boundsInRoot.right <= clock.boundsInRoot.left)
            val format = inRow.single { it.config.getOrNull(SemanticsProperties.TestTag) == "composer-format" }
            assertEquals(listOf("Formatting"), format.config[SemanticsProperties.ContentDescription])
            assertTrue(clock.boundsInRoot.right <= format.boundsInRoot.left)
            assertTrue(format.boundsInRoot.right <= send.left)
            assertEquals(row.center.y, clock.boundsInRoot.center.y, 1f)
            assertEquals("Send stands 12 dp from the right edge", bounds(rule.onRoot()).right - dp(12f), send.right, 1f)
            assertEquals("Send is centred in the row", row.center.y, send.center.y, 1f)
            assertEquals("the row is 56 dp high with its padding", dp(56f), row.height + dp(8f), 1f)
        }
    }

    @Test fun menuCurrentItemIsSelected() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        fun selection(): Map<String, Boolean> = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected) and hasAnyAncestor(isPopup()))
            .fetchSemanticsNodes().associate { n ->
                n.config[SemanticsProperties.Text].first().text to n.config[SemanticsProperties.Selected]
            }
        rule.target("Folder: post").performClick()
        assertEquals(mapOf(POST to true, NOTES to false), selection())
        rule.onNode(hasText(NOTES) and hasClickAction()).performClick()
        rule.target("Language: EN").performClick()
        assertEquals(mapOf("EN" to true, "PL" to false), selection())
        rule.onNode(hasText("PL") and hasClickAction() and hasAnyAncestor(isPopup())).performClick()
        rule.target("Visibility: Public").performClick()
        assertEquals(mapOf("Public" to true, "Draft" to false), selection())
        rule.onNode(hasText("Draft") and hasClickAction() and hasAnyAncestor(isPopup())).assertIsEnabled().performClick()
        assertEquals(listOf("folder:$NOTES", "language:pl", "draft:true"), calls)
        // Where the folder has no draft rule, Draft is there but disabled, and says why in the muted text colour.
        rule.runOnIdle { state = state.copy(draftAllowed = false) }
        rule.target("Visibility: Public").performClick()
        rule.onNode(hasText("Draft", substring = true) and hasClickAction() and hasAnyAncestor(isPopup())).assertIsNotEnabled()
        val why = rule.onNode(hasText("A draft would be published here") and hasAnyAncestor(isPopup()), useUnmergedTree = true)
        assertEquals(colors!!.onSurfaceVariant, why.textLayout().layoutInput.style.color)
    }

    @Test fun sendStateNamesTheMarkedField() {
        var state by mutableStateOf(base.copy(errors = mapOf(ComposerField.Title to FieldError.TitleTooLong(60, 73)), fieldsOpen = true))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field("The tyre gave up."), title = field(LONG_TITLE)) } }
        val send = rule.target("Send")
        send.assertIsNotEnabled()
        assertEquals("Title: Your site allows 60 characters.", send.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        rule.runOnIdle { state = state.copy(errors = mapOf(ComposerField.Description to FieldError.Required)) }
        assertEquals("Description: Your site needs this field.", send.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        rule.runOnIdle { state = state.copy(errors = mapOf(ComposerField.Language to FieldError.Required), fieldsOpen = false) }
        assertEquals("Language: Your site needs this field.", send.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        rule.runOnIdle { state = state.copy(errors = emptyMap(), canSend = true) }
        send.assertIsEnabled()
        assertNull(send.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
    }

    // ---- The header (D.9) ----

    /** One line when the language chip stands beside Close, two when it stands under it. */
    private fun headerLines(close: String = "Close", language: String = "Language"): Int {
        val closeBounds = bounds(rule.target(close))
        val chip = bounds(rule.onNode(hasClickAction() and hasContentDescription(language, substring = true)))
        return if (chip.top >= closeBounds.bottom - 0.5f) 2 else 1
    }

    /** Polish keeps one line with `wpisy` and wraps with `mikroblog`; then the chips start 16 dp from the left edge. */
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun headerWrapsAtTheMeasuredWidths() {
        var state by mutableStateOf(polish)
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FERRY)) } }
        assertEquals(1, headerLines("Zamknij", "Język"))
        assertEquals(dp(56f), bounds(node("composer-header")).height, 1f)
        rule.runOnIdle { state = polish.copy(folders = listOf("src/content/mikroblog", "src/content/wpisy"), folder = "src/content/mikroblog") }
        assertEquals(2, headerLines("Zamknij", "Język"))
        assertEquals("two lines of 48 dp", dp(96f), bounds(node("composer-header")).height, 1f)
        assertEquals("the chips start 16 dp from the left", dp(16f), bounds(rule.target("Język: PL")).left, 1f)
    }

    /** English keeps one line with a short folder name and wraps from about twelve letters. */
    @Test fun headerWrapsInEnglishFromAboutTwelveLetters() {
        var state by mutableStateOf(base)
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        assertEquals(1, headerLines())
        rule.runOnIdle { state = base.copy(folders = listOf("src/content/travelnotes", POST), folder = "src/content/travelnotes") }
        assertEquals("eleven letters", 1, headerLines())
        rule.runOnIdle { state = base.copy(folders = listOf("src/content/microjournals", POST), folder = "src/content/microjournals") }
        assertEquals("thirteen letters", 2, headerLines())
    }

    /** Polish wraps from font scale 1.3 even with a short folder name. */
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi", fontScale = 1.3f)
    fun headerWrapsInPolishAtFontScaleOnePointThree() {
        setScreen(polish, field(FERRY))
        assertEquals(2, headerLines("Zamknij", "Język"))
    }

    @Test fun rootFolderShowsSlash() {
        setScreen(base.copy(folders = listOf("", NOTES), folder = ""), field(FOG))
        val button = rule.target("Folder: /")
        rule.onNode(hasText("/") and hasAnyAncestor(hasContentDescription("Folder: /")), useUnmergedTree = true).assertIsDisplayed()
        button.performClick()
        rule.onNode(hasText("/") and hasAnyAncestor(isPopup()) and SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
            .assertIsDisplayed()
    }

    @Test fun folderButtonOnlyWithAChoice() {
        var state by mutableStateOf(base.copy(folders = listOf(POST)))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        rule.onAllNodes(hasContentDescription("Folder:", substring = true)).assertCountEquals(0)
        // A draft whose folder is no longer listed can still be moved by hand.
        rule.runOnIdle { state = state.copy(folder = "src/content/gone", folderKnown = false) }
        rule.target("Folder: gone").assertTarget48()
    }

    @Test fun chipsSayTheirState() {
        var state by mutableStateOf(base.copy(language = "pl"))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        rule.target("Language: PL").assertIsDisplayed()
        rule.target("Visibility: Public").assertIsDisplayed()
        rule.runOnIdle { state = state.copy(draft = true) }
        rule.target("Visibility: Draft").assertIsDisplayed()
        // No icon on Public, the crossed eye on Draft.
        rule.runOnIdle { state = state.copy(errors = mapOf(ComposerField.Language to FieldError.Required)) }
        val chip = rule.target("Language")
        assertEquals("Your site needs this field.", chip.fetchSemanticsNode().config[SemanticsProperties.Error])
        val label = rule.onNode(hasText("Language") and hasAnyAncestor(hasContentDescription("Language")), useUnmergedTree = true)
        assertEquals(colors!!.error, label.textLayout().layoutInput.style.color)
        // Hidden chips: a folder without a language key, a site without drafts.
        rule.runOnIdle { state = base.copy(languageShown = false, visibilityShown = false) }
        rule.onAllNodes(hasContentDescription("Language", substring = true)).assertCountEquals(0)
        rule.onAllNodes(hasContentDescription("Visibility", substring = true)).assertCountEquals(0)
    }

    @Test fun fieldsHaveTheirLabels() {
        val text = field()
        setScreen(base.copy(fieldsOpen = true, autoTitle = FOG_TITLE), text)
        fun texts(tag: String) = node(tag).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertTrue(texts("composer-title").toString(), "Title" in texts("composer-title"))
        assertTrue(texts("composer-description").toString(), "Description" in texts("composer-description"))
        assertEquals(listOf("Write your post"), texts("composer-text"))
        rule.runOnIdle { text.edit { append(FOG) } }
        // The text keeps its label when the placeholder is gone.
        assertEquals(listOf("Write your post"), texts("composer-text"))
        node("composer-text").assert(hasText(FOG))
    }

    @Test fun formattingStylesLinksWithoutMovingSourceOffsets() {
        val raw = "## Sea\n\n**waves** and [pier](./pier) today."
        val body = field(raw)
        var formatted by mutableStateOf(true)
        rule.setContent {
            WpisnikTheme(dark = false, dynamicColor = false) {
                Screen(base.copy(formatted = formatted), body)
            }
        }
        fun display() = node("composer-text").textLayout().layoutInput.text
        val shown = display()
        assertEquals(raw, shown.text)
        val pier = shown.text.indexOf("pier")
        assertTrue(shown.spanStyles.any { it.start == pier && it.end == pier + 4 && it.item.color == colors!!.primary })
        val waves = shown.text.indexOf("waves")
        assertTrue(shown.spanStyles.any { it.start <= waves && it.end >= waves + 5 && it.item.fontWeight == FontWeight.Bold })
        val first = raw.indexOf("**")
        for (i in listOf(first, first + 1, first + 7, first + 9)) {
            rule.runOnIdle { body.edit { selection = TextRange(i) } }
            assertEquals(raw, display().text)
        }
        val selection = TextRange(raw.indexOf("pier"), first)
        rule.runOnIdle { body.edit { this.selection = selection } }
        assertEquals(raw, display().text)
        rule.runOnIdle { formatted = false }
        assertEquals(raw, display().text)
        assertEquals(raw, body.text.toString())
        assertEquals(selection, body.selection)
        assertFalse(body.undoState.canUndo)
    }

    @Test fun formattingCommandsRemainAvailableWithoutHidingTheComposingWord() {
        val raw = "A **wave** before noon."
        val body = field(raw)
        rule.setContent {
            WpisnikTheme(dark = false, dynamicColor = false) {
                Screen(base.copy(formatted = true), body)
            }
        }
        focus("composer-text")
        val input = checkNotNull(view.onCreateInputConnection(EditorInfo()))
        rule.runOnIdle {
            val before = requireNotNull(input.getTextBeforeCursor(raw.length, 0)).toString()
            val wave = before.indexOf("wave")
            assertTrue(before, wave >= 0)
            input.setComposingRegion(wave, wave + 4)
        }
        val composing = body.composition
        assertEquals(raw, node("composer-text").textLayout().layoutInput.text.text)
        for (name in listOf("Bold", "Italic", "Link", "Heading", "List", "Quote")) {
            rule.target(name).assertIsEnabled()
        }
        val correction = checkNotNull(view.onCreateInputConnection(EditorInfo()))
        rule.runOnIdle { correction.commitText("tide", 1) }
        expectText("only the composing word $composing", body, "A **tide** before noon.")
        assertEquals(TextRange(4, 8), composing)
        rule.target("Bold").assertIsEnabled()
    }

    @Test fun formattingDeletesJustOneCharacterOnEachSideOfTheMarks() {
        val raw = "A **wave** near [pier](./pier) at noon."
        val body = field(raw)
        var on by mutableStateOf(false)
        rule.setContent {
            WpisnikTheme(dark = false, dynamicColor = false) {
                Screen(base.copy(formatted = on), body)
            }
        }
        focus("composer-text")
        for (formatted in listOf(false, true)) {
            rule.runOnIdle { on = formatted }
            for (at in listOf(2, 4, 8, 10, 16, 17, 21, 30)) {
                for (back in listOf(false, true)) {
                    rule.runOnIdle { body.edit { selection = TextRange(at) } }
                    key(if (back) KeyEvent.KEYCODE_DEL else KeyEvent.KEYCODE_FORWARD_DEL)
                    val index = if (back) at - 1 else at
                    expectText("delete at $at back=$back formatted=$formatted", body, raw.removeRange(index, index + 1))
                    key(KeyEvent.KEYCODE_Z, CTRL)
                    expectText("undo", body, raw)
                }
            }
        }
    }

    @Test fun textUsesTheMarkdownStyleAndTheTextColour() {
        setScreen(writing, field(WRITING))
        val layout = node("composer-text").textLayout()
        val text = layout.layoutInput.text
        fun styleAt(sub: String): List<SpanStyle> {
            val at = text.text.indexOf(sub)
            return text.spanStyles.filter { it.start <= at && at < it.end }.map { it.item }
        }
        assertEquals(colors!!.onSurface, layout.layoutInput.style.color)
        assertTrue(styleAt("czereśnie").any { it.fontWeight == FontWeight.Bold })
        assertTrue(styleAt("#podroz").any { it.color == colors!!.primary })
        assertTrue(styleAt("**").any { it.color == colors!!.onSurfaceVariant })
        assertTrue(styleAt("Rozkład").any { it.fontWeight == FontWeight.Bold })
        assertTrue(styleAt("https://example.org").any { it.color == colors!!.onSurfaceVariant })
        assertTrue(styleAt("stronie przystani").none { it.color != Color.Unspecified })
    }

    @Test fun suggestionsAreChipsUnderTheirName() {
        setScreen(writing, field(WRITING))
        node("composer-suggestions").assert(hasContentDescription("Tags used before"))
        val chip = rule.onNode(hasText("#prom") and hasAnyAncestor(hasTestTag("composer-suggestions")), useUnmergedTree = true)
        assertEquals(colors!!.primary, chip.textLayout().layoutInput.style.color)
        rule.target("#przystan").performClick()
        assertEquals(listOf("tag:przystan"), calls)
        // The bottom row has no hairline of its own under the suggestions: its 4 dp padding follows them directly.
        assertEquals(bounds(node("composer-suggestions")).bottom + dp(4f), bounds(node("composer-bottom")).top, 1f)
    }

    @Test fun tapBelowTheTextPutsTheCursorAtTheEnd() {
        val text = TextFieldState(FOG, TextRange(0))
        setScreen(base.copy(autoTitle = FOG_TITLE), text)
        // A tap inside the text keeps its place.
        node("composer-text").performTouchInput { click(center) }
        rule.runOnIdle { assertTrue(text.selection.start < FOG.length) }
        val fields = bounds(node("composer-fields"))
        rule.onNodeWithTag("composer-fields").performTouchInput { click(androidx.compose.ui.geometry.Offset(width / 2f, fields.height - 20f)) }
        rule.runOnIdle { assertEquals(TextRange(FOG.length), text.selection) }
        assertEquals(true, node("composer-text").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused))
    }

    /** While sending, Send shows its ring and keeps its colours, but takes no tap. */
    @Test fun sendShowsItsBusyStateWhileSending() {
        setScreen(base.copy(autoTitle = FOG_TITLE, busy = Busy.Sending), field(FOG))
        val send = rule.target("Send").assertIsNotEnabled()
        assertEquals("Sending", send.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        rule.onNode(hasTestTag("composer-sending") and hasAnyAncestor(hasTestTag("composer-bottom")), useUnmergedTree = true).assertIsDisplayed()
        send.performClick()
        assertEquals(emptyList<String>(), calls)
    }

    /** Send keeps its width when it turns busy: in place of the icon, or over the label that stays in the layout unseen. */
    @Test fun sendKeepsItsWidthWhenBusy() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE, canSend = true))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        for ((draft, label) in listOf(false to "Send", true to "Send as draft")) {
            rule.runOnIdle { state = state.copy(draft = draft, busy = null) }
            val idle = bounds(rule.target(label))
            rule.runOnIdle { state = state.copy(busy = Busy.Sending) }
            val busy = bounds(rule.target(label))
            assertEquals("$label keeps its width", idle.width, busy.width, 0.5f)
            assertEquals("$label keeps its place", idle.left, busy.left, 0.5f)
            val ring = bounds(rule.onNode(hasTestTag("composer-sending"), useUnmergedTree = true))
            if (draft) {
                assertEquals("the ring stands centred over the label", busy.center.x, ring.center.x, 1f)
            } else {
                assertEquals("the ring takes the icon's place, 20 dp from the end", busy.right - dp(20f), ring.right, 1f)
            }
        }
    }

    /** A title or description of only white space is automatic: its block shows the value it will get. */
    @Test fun blankTitleAndDescriptionShowTheirAutomaticValues() {
        setScreen(
            base.copy(fieldsOpen = true, autoTitle = FOG_TITLE, autoDescription = "We waited an hour with tea from the flask."),
            field(FOG), title = field("  "), description = field(" "),
        )
        fun texts(tag: String) = node(tag).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertTrue(texts("composer-title").toString(), FOG_TITLE in texts("composer-title"))
        assertTrue(texts("composer-title").toString(), "automatic" in texts("composer-title"))
        assertTrue(texts("composer-description").toString(), "We waited an hour with tea from the flask." in texts("composer-description"))
    }

    /** The placeholder starts 3 dp after the text's own start, so the caret does not touch its first letter. */
    @Test fun placeholderStandsClearOfTheCaret() {
        setScreen(base, field())
        val fieldLeft = bounds(node("composer-text")).left
        val placeholder = bounds(rule.onNode(hasText("Write your post") and hasAnyAncestor(hasTestTag("composer-text")), useUnmergedTree = true))
        assertEquals(fieldLeft + dp(19f), placeholder.left, 0.5f)
    }

    /**
     * Every message is a bar drawn from the state in the one slot above the bottom row: the ordinary ones without a
     * button, SaveFailed with Retry, which stays for as long as the state holds it and is disabled while a write runs.
     */
    @Test fun messagesAreBarsAndSaveFailedOffersRetry() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        for ((message, sentence) in listOf(
            ComposerMessage.CannotSendHere to "This post cannot be sent to this folder. Check Where posts go in Settings.",
            ComposerMessage.NoFreeName to "Change the title to get another file name.",
            ComposerMessage.SendFailed to "Could not save the post. Try again.",
        )) {
            rule.runOnIdle { state = state.copy(message = message) }
            rule.onNodeWithText(sentence).assertIsDisplayed()
            assertTrue("$sentence stands above the bottom row", bounds(rule.onNodeWithText(sentence)).bottom <= bounds(node("composer-bottom")).top)
            rule.onAllNodes(hasText("Retry")).assertCountEquals(0)
            rule.runOnIdle { state = state.copy(message = null) }
            rule.onAllNodes(hasText(sentence)).assertCountEquals(0)
        }
        calls.clear()
        rule.runOnIdle { state = state.copy(message = ComposerMessage.SaveFailed) }
        rule.onNodeWithText("Could not save the post.").assertIsDisplayed()
        rule.mainClock.advanceTimeBy(10_000)
        // Kept: it has no timeout and is not reported shown.
        rule.onNodeWithText("Could not save the post.").assertIsDisplayed()
        assertEquals(emptyList<String>(), calls)
        rule.target("Retry").assertIsEnabled().performClick()
        assertEquals(listOf("retry"), calls)
        // Retry stays while the state holds SaveFailed; while a write runs it is disabled.
        rule.target("Retry").assertIsDisplayed()
        rule.runOnIdle { state = state.copy(busy = Busy.Saving) }
        rule.target("Retry").assertIsDisplayed().assertIsNotEnabled()
        rule.runOnIdle { state = state.copy(busy = null) }
        rule.target("Retry").assertIsEnabled()
        rule.runOnIdle { state = state.copy(message = null) }
        rule.onAllNodes(hasText("Could not save the post.")).assertCountEquals(0)
        rule.onAllNodes(hasText("Retry")).assertCountEquals(0)
    }

    // The messages' state, held here as the view model holds it: a different message, or one filling an empty slot,
    // gets a new id, and messageShown(id) clears the message only for the id that is current.
    private var messages by mutableStateOf(base)
    private var lastMessageId = 0L
    private val messageText = field(FOG)

    private fun withMessage(state: ComposerState, message: ComposerMessage?): ComposerState =
        state.copy(message = message, messageId = if (message != null && message != state.message) ++lastMessageId else state.messageId)

    /**
     * The screen on [messages] with the clock in the test's hand; [restoration] recreates it as a rotation does, and
     * [host] stands for the route's lifecycle, the one the screen reads.
     */
    private fun setMessages(start: ComposerState, restoration: StateRestorationTester? = null, host: LifecycleOwner? = null) {
        messages = withMessage(start.copy(message = null), start.message)
        rule.mainClock.autoAdvance = false
        val content: @Composable () -> Unit = {
            WpisnikTheme(dark = false, dynamicColor = false) {
                val screen: @Composable () -> Unit = {
                    ComposerScreen(
                        messages, messageText, noTitle, noDescription, open, frozen = { false },
                        onClose = {}, onFolder = {}, onLanguage = {}, onDraft = {}, onToggleFields = {}, onSuggestion = {},
                        onSend = {}, onAuthorSave = { _, _ -> }, onAuthorDismiss = {},
                        onMessageShown = { id ->
                            calls += "shown:${messages.message}"
                            if (id == messages.messageId) messages = withMessage(messages, null)
                        },
                        onRetrySave = { calls += "retry" },
                    )
                }
                if (host != null) CompositionLocalProvider(LocalLifecycleOwner provides host, content = screen) else screen()
            }
        }
        if (restoration != null) restoration.setContent(content) else rule.setContent(content)
        frames()
    }

    /** Sets the message as the view model does, and lets the screen draw it. */
    private fun say(message: ComposerMessage?) {
        messages = withMessage(messages, message)
        Snapshot.sendApplyNotifications()
        frames()
    }

    /** A lifecycle owner for the route, moved by the test: started, stopped (not destroyed), started again. */
    private class Host : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    /**
     * The time on screen is time while the route is at least started: stopping it partway through stops the time,
     * and coming back starts the message's time again from the beginning. It is acknowledged once, after a full time.
     */
    @Test fun messageTimeRunsOnlyWhileTheRouteIsStarted() {
        val host = Host()
        setMessages(base.copy(autoTitle = FOG_TITLE, message = ComposerMessage.NoFreeName), host = host)
        val start = rule.mainClock.currentTime
        frames(start + 2_000)
        rule.runOnUiThread { host.registry.currentState = Lifecycle.State.CREATED }
        frames(start + 10_000)
        assertEquals("not counted while stopped", emptyList<String>(), calls)
        assertEquals(ComposerMessage.NoFreeName, messages.message)
        rule.runOnUiThread { host.registry.currentState = Lifecycle.State.RESUMED }
        frames()
        val back = rule.mainClock.currentTime
        assertEquals(1, shown(noName))
        frames(back + 3_800)
        assertEquals("its time started again on return", emptyList<String>(), calls)
        assertEquals(1, shown(noName))
        frames(back + 4_200)
        assertEquals(listOf("shown:NoFreeName"), calls)
        assertEquals(0, shown(noName))
        frames(back + 15_000)
        assertEquals("once", listOf("shown:NoFreeName"), calls)
    }

    /** Moves the test's clock on to [until] (milliseconds of the clock), then draws two frames. */
    private fun frames(until: Long = rule.mainClock.currentTime) {
        val now = rule.mainClock.currentTime
        if (until > now) rule.mainClock.advanceTimeBy(until - now)
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
    }

    private val sendHere = "This post cannot be sent to this folder. Check Where posts go in Settings."
    private val noName = "Change the title to get another file name."

    private fun shown(sentence: String) = rule.onAllNodes(hasText(sentence)).fetchSemanticsNodes().size

    /** A message is acknowledged once, after the standard short snackbar time on screen, and not before. */
    @Test fun messageIsAcknowledgedOnceAfterItsTime() {
        setMessages(base.copy(autoTitle = FOG_TITLE, message = ComposerMessage.CannotSendHere))
        val start = rule.mainClock.currentTime
        assertEquals(1, shown(sendHere))
        frames(start + 3_800)
        assertEquals("not before its time", emptyList<String>(), calls)
        assertEquals(1, shown(sendHere))
        frames(start + 4_200)
        assertEquals(listOf("shown:CannotSendHere"), calls)
        assertEquals(0, shown(sendHere))
        frames(start + 15_000)
        assertEquals("once", listOf("shown:CannotSendHere"), calls)
    }

    /** A second message replaces the first at once and starts its own time; only the second is acknowledged. */
    @Test fun secondMessageReplacesTheFirstAndOnlyItIsAcknowledged() {
        setMessages(base.copy(autoTitle = FOG_TITLE, message = ComposerMessage.CannotSendHere))
        val first = rule.mainClock.currentTime
        frames(first + 2_000)
        say(ComposerMessage.NoFreeName)
        val second = rule.mainClock.currentTime
        assertEquals(0, shown(sendHere))
        assertEquals(1, shown(noName))
        // The first one's time passes: nothing is acknowledged for it.
        frames(first + 4_500)
        assertEquals(emptyList<String>(), calls)
        assertEquals(1, shown(noName))
        frames(second + 4_200)
        assertEquals(listOf("shown:NoFreeName"), calls)
        assertEquals(0, shown(noName))
        // The same message set again while it is shown changes nothing: its time runs on.
        say(ComposerMessage.NoFreeName)
        val third = rule.mainClock.currentTime
        frames(third + 2_000)
        say(ComposerMessage.NoFreeName)
        frames(third + 3_800)
        assertEquals(listOf("shown:NoFreeName"), calls)
        frames(third + 4_200)
        assertEquals(listOf("shown:NoFreeName", "shown:NoFreeName"), calls)
    }

    /** SaveFailed replaces an ordinary message; after a Retry that saves, nothing that was replaced comes back. */
    @Test fun saveFailedReplacingAMessageLeavesNothingAfterRetry() {
        setMessages(base.copy(autoTitle = FOG_TITLE, canSend = true, message = ComposerMessage.CannotSendHere))
        frames(rule.mainClock.currentTime + 500)
        say(ComposerMessage.NoFreeName)
        frames(rule.mainClock.currentTime + 500)
        say(ComposerMessage.SaveFailed)
        assertEquals(0, shown(sendHere))
        assertEquals(0, shown(noName))
        assertEquals(1, shown("Could not save the post."))
        rule.target("Retry").performSemanticsAction(SemanticsActions.OnClick)
        // The retry saved: the view model clears SaveFailed.
        say(null)
        repeat(20) {
            frames(rule.mainClock.currentTime + 500)
            assertEquals(0, shown(sendHere))
            assertEquals(0, shown(noName))
            assertEquals(0, shown("Could not save the post."))
        }
        assertEquals(listOf("retry"), calls)
    }

    /** A rotation with a message in the state draws it again and starts its time again; it is acknowledged once. */
    @Test fun rotationWithAMessageShowsItAndAcknowledgesItOnce() {
        val restoration = StateRestorationTester(rule)
        setMessages(base.copy(autoTitle = FOG_TITLE, message = ComposerMessage.NoFreeName), restoration)
        frames(rule.mainClock.currentTime + 2_500)
        assertEquals(emptyList<String>(), calls)
        rotate(restoration)
        val again = rule.mainClock.currentTime
        assertEquals(1, shown(noName))
        // Its time started again with the new screen: 2.5 s before plus 3.8 s after is past one time, but not this one's.
        frames(again + 3_800)
        assertEquals(emptyList<String>(), calls)
        assertEquals(1, shown(noName))
        frames(again + 4_200)
        assertEquals(listOf("shown:NoFreeName"), calls)
        assertEquals(0, shown(noName))
        // Acknowledged, it left the state: the next rotation shows nothing.
        rotate(restoration)
        frames(rule.mainClock.currentTime + 5_000)
        assertEquals(0, shown(noName))
        assertEquals(listOf("shown:NoFreeName"), calls)
    }

    /** The composition is disposed and composed again with its saved state, as on a rotation; the clock moves by frames only. */
    private fun rotate(restoration: StateRestorationTester) {
        rule.mainClock.autoAdvance = true
        restoration.emulateSavedInstanceStateRestore()
        rule.mainClock.autoAdvance = false
        frames()
    }

    /**
     * Busy Send is one accessible button: its label, disabled, and the state "Sending". The ring is decoration, with no
     * progress stop of its own. Accessibility services get the unmerged nodes: the label of Send as draft, skipped in
     * drawing, is still a node they read (visible), where a label drawn with alpha zero would be left out.
     */
    @Test fun busySendHasOneNamedSendingButton() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE, busy = Busy.Sending, draft = true))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        val provider = { checkNotNull(view.accessibilityNodeProvider) }
        for ((draft, label) in listOf(true to "Send as draft", false to "Send")) {
            rule.runOnIdle { state = state.copy(draft = draft) }
            val send = rule.onNodeWithTag("composer-send").fetchSemanticsNode()
            assertEquals(listOf(label), send.config[SemanticsProperties.Text].map { it.text })
            assertTrue("$label is disabled", SemanticsProperties.Disabled in send.config)
            assertEquals("Sending", send.config[SemanticsProperties.StateDescription])
            assertFalse("$label has no progress of its own", SemanticsProperties.ProgressBarRangeInfo in send.config)
            rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true)
                .assertCountEquals(0)
            // What Android's accessibility services get: the button, and the nodes under it.
            val button = rule.runOnIdle { provider().createAccessibilityNodeInfo(send.id)!! }
            assertTrue("$label is one stop", button.isScreenReaderFocusable)
            assertFalse(button.isEnabled)
            assertEquals("Sending", button.stateDescription?.toString())
            assertTrue(button.isVisibleToUser)
            val inside = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
            fun collect(node: SemanticsNode) = node.children.forEach { child ->
                rule.runOnIdle { provider().createAccessibilityNodeInfo(child.id) }?.let { inside += it }
            }
            collect(rule.onNodeWithTag("composer-send", useUnmergedTree = true).fetchSemanticsNode())
            val named = inside.filter { it.text?.toString() == label }
            assertEquals("$label is read once", 1, named.size)
            assertTrue("$label is read: its node is visible to accessibility", named.single().isVisibleToUser)
            assertTrue("no node under $label is a progress stop", inside.none { it.rangeInfo != null || it.isScreenReaderFocusable })
        }
    }

    @Test fun authorDialogIsTheSharedOneKeyedByTheAsk() {
        var state by mutableStateOf(base.copy(autoTitle = FOG_TITLE, author = AuthorAsk(1, saving = false, failed = false)))
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(state, field(FOG)) } }
        rule.assertNamedDialog("Author")
        assertEquals(320f, rule.assertSharedDialog(colors!!.surfaceContainerLowest), 0.5f)
        rule.onNode(hasText("Every post is saved under a name. Set yours once.") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        // Opened with an empty name, the Name field has focus; the sentence breaks into balanced lines.
        rule.onNodeWithTag("author-name").assertIsFocused()
        val sentence = rule.onNode(hasText("Every post is saved under a name. Set yours once.") and hasAnyAncestor(isDialog()), useUnmergedTree = true)
        assertEquals(LineBreak.Heading, sentence.textLayout().layoutInput.style.lineBreak)
        rule.assertInsidePanel("Cancel")
        rule.assertInsidePanel("Save")
        rule.onNodeWithTag("author-name").performTextInput("Ola")
        rule.onNodeWithTag("author-email").performTextInput("ola@example.org")
        rule.onNode(hasText("Save") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        assertEquals(listOf("author:Ola:ola@example.org"), calls)
        // A failed save keeps the typed values (the same ask); a new ask starts fresh.
        rule.runOnIdle { state = state.copy(author = AuthorAsk(1, saving = false, failed = true)) }
        rule.onNodeWithTag("author-name").assert(hasText("Ola"))
        rule.runOnIdle { state = state.copy(author = AuthorAsk(2, saving = false, failed = false)) }
        assertEquals("", rule.onNodeWithTag("author-name").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        rule.onNode(hasText("Cancel") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        assertEquals(listOf("author:Ola:ola@example.org", "dismiss"), calls)
    }

    // ---- Large text (E.2, I) ----

    private fun assertNotCutAcross(where: String) {
        val texts = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(hasTestTag(where)), useUnmergedTree = true)
        val window = bounds(rule.onRoot())
        for (i in texts.fetchSemanticsNodes().indices) {
            val n = texts[i]
            val layout = n.textLayout()
            val node = n.fetchSemanticsNode()
            val what = "$where: ${layout.layoutInput.text}"
            for (line in 0 until layout.lineCount) {
                assertFalse("$what ellipsized", layout.isLineEllipsized(line))
                assertTrue("$what: line $line runs past its box", layout.getLineRight(line) <= node.size.width + 0.5f)
            }
            assertFalse("$what is cut by its height", layout.didOverflowHeight)
            assertEquals("$what is laid out whole", layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
            val shown = node.boundsInRoot
            assertEquals("$where: ${layout.layoutInput.text} is whole across", node.size.width.toFloat(), shown.width, 1f)
            assertTrue("$where: ${layout.layoutInput.text} inside the window", shown.left >= window.left - 0.5f && shown.right <= window.right + 0.5f)
        }
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi", fontScale = 2f)
    fun largePolishTextIsWholeAndSendStaysOnScreen() {
        setScreen(polish.copy(draft = true), field(FERRY))
        assertEquals(2, headerLines("Zamknij", "Język"))
        assertNotCutAcross("composer-header")
        assertNotCutAcross("composer-bottom")
        val send = bounds(rule.target("Wyślij jako szkic"))
        val window = bounds(rule.onRoot())
        assertTrue("$send inside $window", send.left >= window.left && send.right <= window.right && send.bottom <= window.bottom)
        // The title line keeps its label and preview on one line.
        val line = bounds(node("composer-title-line"))
        val label = bounds(rule.onNode(hasText("Tytuł") and hasAnyAncestor(hasTestTag("composer-title-line")), useUnmergedTree = true))
        val preview = bounds(rule.onNode(hasText(FERRY_TITLE) and hasAnyAncestor(hasTestTag("composer-title-line")), useUnmergedTree = true))
        assertTrue(label.top < preview.bottom && preview.top < label.bottom && label.bottom <= line.bottom)
        for (target in listOf("Zamknij", "Folder: wpisy", "Język: PL", "Widoczność: Szkic", "Wyślij jako szkic")) rule.target(target).assertTarget48()
    }

    @Test @Config(qualifiers = "pl-w360dp-h400dp-xhdpi", fontScale = 2f)
    fun shortWindowStillShowsALineOfTextAboveTheBottomRow() {
        setScreen(polish.copy(draft = true), field("Prom spóźnił się dwie godziny."))
        val text = node("composer-text")
        // The field's node holds its 14 dp top padding; its first line must end above the bottom row.
        val firstLineBottom = bounds(text).top + dp(14f) + text.textLayout().getLineBottom(0)
        val bottomRow = bounds(node("composer-bottom"))
        assertTrue("the first line ends at $firstLineBottom, the bottom row starts at ${bottomRow.top}", firstLineBottom <= bottomRow.top)
        assertTrue(bounds(rule.target("Wyślij jako szkic")).bottom <= bounds(rule.onRoot()).bottom)
    }

    // ---- The freeze: the view model's gate and read-only fields (notes for Task 10c) ----

    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val io = Executors.newSingleThreadExecutor()
    private val fake = HeldOutbox()
    private var siteGate: CountDownLatch? = null

    @After fun tearDown() {
        fake.hold?.countDown()
        siteGate?.countDown()
        owner.viewModelStore.clear()
        io.shutdown()
    }

    private fun model(io: CoroutineDispatcher = this.io.asCoroutineDispatcher()): ComposerViewModel =
        ViewModelProvider(owner, viewModelFactory {
            initializer {
                ComposerViewModel(
                    outbox = fake,
                    site = {
                        siteGate?.await(30, TimeUnit.SECONDS)
                        Site("git@git.example.org:ola/blog.git", "main", workedExample)
                    },
                    saveAuthor = { CompletableDeferred(true) },
                    cure = {},
                    usedTags = { emptyList() },
                    defaultLanguage = null,
                    id = null,
                    io = io,
                )
            }
        })[ComposerViewModel::class.java]

    private fun setModel(vm: ComposerViewModel, onMessageShown: (Long) -> Unit = vm::messageShown) = rule.setContent {
        WpisnikTheme(dark = false, dynamicColor = false) {
            val state by vm.state.collectAsState()
            view = LocalView.current
            inputMode = LocalInputModeManager.current
            ComposerScreen(
                state, vm.text, vm.title, vm.description, vm.gate, vm::frozenNow,
                onClose = vm::close, onFolder = vm::chooseFolder, onLanguage = vm::chooseLanguage, onDraft = vm::chooseDraft,
                onToggleFields = vm::toggleFields, onSuggestion = vm::takeSuggestion, onSend = vm::send,
                onAuthorSave = vm::saveAuthorAndSend, onAuthorDismiss = vm::dismissAuthor, onMessageShown = onMessageShown,
                onRetrySave = vm::retrySave,
                onToggleFormatting = vm::toggleFormatting, onFormat = vm::format,
            )
        }
    }

    private val all = listOf("composer-text", "composer-title", "composer-description")

    private fun fieldOf(vm: ComposerViewModel, tag: String) = when (tag) {
        "composer-text" -> vm.text
        "composer-title" -> vm.title
        else -> vm.description
    }

    /** Dispatches one hardware key, down and up, to the screen's view, in the current main-thread turn. */
    private fun sendKey(code: Int, meta: Int = 0) {
        val t = android.os.SystemClock.uptimeMillis()
        view.dispatchKeyEvent(HardwareKey(t, KeyEvent.ACTION_DOWN, code, meta))
        view.dispatchKeyEvent(HardwareKey(t, KeyEvent.ACTION_UP, code, meta))
    }

    private fun key(code: Int, meta: Int = 0) = rule.runOnIdle { sendKey(code, meta) }

    private fun focus(tag: String) {
        rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.RequestFocus)
        rule.waitForIdle()
    }

    private fun expectText(what: String, state: TextFieldState, text: String) =
        rule.runOnIdle { assertEquals(what, text, state.text.toString()) }

    /** The three shortcuts that change a field's history: Undo, Redo and Redo by Ctrl+Y. */
    private val history = listOf(Triple("Undo", KeyEvent.KEYCODE_Z, CTRL), Triple("Redo", KeyEvent.KEYCODE_Z, CTRL or SHIFT),
        Triple("Redo by Ctrl+Y", KeyEvent.KEYCODE_Y, CTRL))

    /**
     * While the editor is editable, by hardware keys: each of [tags] ends holding "a" with one Undo step ("a" itself) and
     * one Redo step (a "b" typed before it, then undone). On the way Ctrl+Z, Ctrl+Shift+Z and Ctrl+Y are each shown to
     * change the field, so a refusal later is the freeze's doing and not an empty history.
     */
    private fun prepareHistory(vm: ComposerViewModel, tags: List<String> = all) {
        for (tag in tags) {
            val state = fieldOf(vm, tag)
            focus(tag)
            key(KeyEvent.KEYCODE_A)
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            key(KeyEvent.KEYCODE_B)
            expectText("$tag takes typing", state, "ba")
            key(KeyEvent.KEYCODE_Z, CTRL)
            expectText("Undo works in $tag while editable", state, "a")
            key(KeyEvent.KEYCODE_Z, CTRL or SHIFT)
            expectText("Redo works in $tag while editable", state, "ba")
            key(KeyEvent.KEYCODE_Z, CTRL)
            expectText("Undo again in $tag", state, "a")
            key(KeyEvent.KEYCODE_Y, CTRL)
            expectText("Ctrl+Y redoes in $tag while editable", state, "ba")
            key(KeyEvent.KEYCODE_Z, CTRL)
            expectText("one step each way in $tag", state, "a")
        }
    }

    /** Loaded, with the title and description blocks open. */
    private fun loadedModel(io: CoroutineDispatcher = this.io.asCoroutineDispatcher()): ComposerViewModel {
        val vm = model(io)
        setModel(vm)
        await("loaded") { vm.state.value.loaded }
        rule.runOnIdle { vm.toggleFields() }
        return vm
    }

    /**
     * In the frozen state now: each of [tags] is read-only, and after each key (typing, Ctrl+Z, Ctrl+Shift+Z, Ctrl+Y)
     * it still has focus and still holds [text]. A stale input connection commits nothing either.
     */
    private fun assertRefused(vm: ComposerViewModel, tags: List<String> = all, text: String = "a") {
        for (tag in tags) {
            val state = fieldOf(vm, tag)
            focus(tag)
            rule.onNodeWithTag(tag).assert(SemanticsMatcher.expectValue(SemanticsProperties.IsEditable, false))
            for ((what, code, meta) in listOf(Triple("typing", KeyEvent.KEYCODE_X, 0)) + history) {
                key(code, meta)
                rule.onNodeWithTag(tag).assertIsFocused()
                expectText("$what into $tag while frozen", state, text)
            }
            view.onCreateInputConnection(EditorInfo())?.let { input -> rule.runOnIdle { input.commitText("y", 1) } }
            expectText("an input connection commit into $tag while frozen", state, text)
        }
    }

    /** The gate alone: an input connection commit into [tag], in the same main-thread turn that freezes the editor, gets nothing in. */
    private fun assertGateRefusesInTheSameTurn(vm: ComposerViewModel, tag: String, freeze: () -> Unit) {
        focus(tag)
        val input = checkNotNull(view.onCreateInputConnection(EditorInfo()))
        val state = fieldOf(vm, tag)
        val before = state.text.toString()
        rule.runOnUiThread {
            freeze()
            input.commitText("y", 1)
            assertEquals("the gate, $tag", before, state.text.toString())
        }
    }

    /**
     * Waits up to 10 s of real time for work on the io thread. The rule's own wait counts the test clock, which a
     * focused field's cursor animation moves on by a frame per round, faster than a real thread finishes.
     */
    private fun await(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            rule.waitForIdle()
            if (condition()) return
            check(System.nanoTime() < end) { "$what: not within 10 s" }
            Thread.sleep(10)
        }
    }

    private fun idle(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        rule.waitForIdle()
    }

    /** Before the load nothing can be typed, and there is no history yet: the view model clears it when it loads. */
    @Test fun frozenBeforeLoadRefusesTypingUndoAndRedo() {
        siteGate = CountDownLatch(1)
        val vm = model()
        setModel(vm)
        rule.runOnIdle { vm.toggleFields() }
        assertFalse(vm.state.value.loaded)
        assertRefused(vm, listOf("composer-text", "composer-title"), text = "")
        siteGate!!.countDown()
        await("loaded") { vm.state.value.loaded }
        focus("composer-text")
        key(KeyEvent.KEYCODE_F)
        expectText("typing after the load", vm.text, "f")
    }

    @Test fun frozenWhileClosingRefusesTypingUndoAndRedo() {
        val vm = loadedModel()
        prepareHistory(vm)
        await("idle") { vm.state.value.busy == null }
        fake.hold = CountDownLatch(1)
        assertGateRefusesInTheSameTurn(vm, "composer-text") { vm.close() }
        assertEquals(Busy.Closing, vm.state.value.busy)
        assertRefused(vm)
    }

    @Test fun frozenWhileSendingRefusesTypingUndoAndRedo() {
        val vm = loadedModel()
        prepareHistory(vm)
        idle(400)
        await("can send") { vm.state.value.canSend }
        fake.hold = CountDownLatch(1)
        assertGateRefusesInTheSameTurn(vm, "composer-title") { vm.send() }
        assertEquals(Busy.Sending, vm.state.value.busy)
        assertRefused(vm)
    }

    @Test fun frozenWhileSavingRefusesTypingUndoAndRedo() {
        fake.saveFails = true
        val vm = loadedModel()
        prepareHistory(vm)
        await("SaveFailed") { vm.state.value.message == ComposerMessage.SaveFailed }
        fake.saveFails = false
        fake.hold = CountDownLatch(1)
        assertGateRefusesInTheSameTurn(vm, "composer-description") { vm.retrySave() }
        assertEquals(Busy.Saving, vm.state.value.busy)
        assertRefused(vm)
    }

    @Test fun frozenUnderTheAuthorDialogRefusesTypingUndoAndRedo() {
        fake.answer = SendOutcome.NoAuthor
        val vm = loadedModel()
        prepareHistory(vm)
        idle(400)
        await("can send") { vm.state.value.canSend }
        rule.runOnIdle { vm.send() }
        await("the author dialog") { vm.state.value.author != null }
        rule.assertNamedDialog("Author")
        assertRefused(vm)
    }

    /** Closed and not busy: a failed close, then a retry that saves and closes. */
    @Test fun closedRefusesTypingUndoAndRedo() {
        val vm = loadedModel()
        prepareHistory(vm)
        await("idle") { vm.state.value.busy == null }
        fake.saveFails = true
        rule.runOnIdle { vm.close() }
        await("the close failed") { vm.state.value.message == ComposerMessage.SaveFailed && vm.state.value.busy == null }
        fake.saveFails = false
        rule.runOnIdle { vm.retrySave() }
        await("closed") { vm.state.value.closed }
        assertNull(vm.state.value.busy)
        assertRefused(vm)
    }

    /**
     * A hardware Undo or Redo in the same main-thread turn as the freeze, before the fields are read-only, changes
     * nothing: the screen asks the view model whether it is frozen when the key arrives. Each freeze is a retry of a
     * failed save, held until the key is checked, then failing again, so the next freeze can follow.
     */
    @Test fun sameTurnHistoryCannotChangeFrozenDraft() {
        fake.saveFails = true
        val vm = loadedModel()
        val tags = listOf("composer-text", "composer-title", "composer-description")
        prepareHistory(vm, tags)
        await("SaveFailed") { vm.state.value.message == ComposerMessage.SaveFailed }
        for (tag in tags) {
            val state = fieldOf(vm, tag)
            focus(tag)
            for ((what, code, meta) in history) {
                await("editable") { vm.state.value.busy == null }
                rule.onNodeWithTag(tag).assert(SemanticsMatcher.expectValue(SemanticsProperties.IsEditable, true))
                val held = CountDownLatch(1)
                fake.hold = held
                rule.runOnUiThread {
                    vm.retrySave()
                    assertTrue(vm.frozenNow())
                    sendKey(code, meta)
                    assertEquals("$what in the turn of the freeze, $tag", "a", state.text.toString())
                }
                rule.onNodeWithTag(tag).assertIsFocused()
                expectText("$what in the turn of the freeze, $tag, afterwards", state, "a")
                held.countDown()
            }
        }
    }

    /** A retry that fails before the screen ever saw Saving keeps Retry: it is drawn from the state, not consumed. */
    @Test fun fastFailedRetryKeepsRetryVisible() {
        fake.saveFails = true
        // The outbox calls run inline, so the retry is over before the screen is composed again.
        val vm = loadedModel(io = Dispatchers.Unconfined)
        focus("composer-text")
        key(KeyEvent.KEYCODE_F)
        await("SaveFailed") { vm.state.value.message == ComposerMessage.SaveFailed }
        val retry = rule.target("Retry").assertIsEnabled()
        retry.performClick()
        assertEquals(ComposerMessage.SaveFailed, vm.state.value.message)
        assertNull(vm.state.value.busy)
        rule.target("Retry").assertIsDisplayed().assertIsEnabled()
    }

    // ---- Fix round 3: an acknowledgement names the presentation it is for ----

    /**
     * A refusal's timer runs out and a new refusal arrives with no frame drawn between them, in both orders. The view
     * model's outbox calls run inline (Unconfined), so a Send finishes inside the timer's callback. The new refusal is
     * shown for its own full time and acknowledged once at its end.
     */
    @Test fun replacementBeforeAFrameKeepsItsOwnTime() {
        val vm = model(io = Dispatchers.Unconfined)
        var interleave: ((Long) -> Unit)? = null
        val acknowledged = mutableListOf<Long>()
        setModel(vm) { id ->
            acknowledged += id
            interleave?.invoke(id) ?: vm.messageShown(id)
        }
        await("loaded") { vm.state.value.loaded }
        focus("composer-text")
        key(KeyEvent.KEYCODE_F)
        idle(400)
        await("can send") { vm.state.value.canSend }
        rule.mainClock.autoAdvance = false

        // The timer's callback first, then the same refusal again: an emptied slot filled in the same turn.
        fake.answer = SendOutcome.NoFreeName
        rule.runOnUiThread { vm.send() }
        frames()
        val first = rule.mainClock.currentTime
        val firstId = vm.state.value.messageId
        interleave = { id ->
            vm.messageShown(id)
            assertNull(vm.state.value.message)
            vm.send()
            assertEquals(ComposerMessage.NoFreeName, vm.state.value.message)
            assertNotEquals(id, vm.state.value.messageId)
        }
        frames(first + 4_100)
        interleave = null
        assertEquals(listOf(firstId), acknowledged)
        val refilled = rule.mainClock.currentTime
        assertEquals(ComposerMessage.NoFreeName, vm.state.value.message)
        frames(refilled + 3_500)
        assertEquals("the new one has its own time", listOf(firstId), acknowledged)
        assertEquals(1, shown(noName))
        frames(refilled + 4_300)
        assertEquals(2, acknowledged.size)
        assertNull("acknowledged at the end of its own time", vm.state.value.message)

        // The new refusal first, then the old timer's callback: the stale acknowledgement clears nothing.
        rule.runOnUiThread { vm.send() }
        frames()
        val second = rule.mainClock.currentTime
        interleave = { id ->
            fake.answer = SendOutcome.Refused(listOf(PostFile.Problem.UnknownFolder))
            vm.send()
            assertEquals(ComposerMessage.CannotSendHere, vm.state.value.message)
            vm.messageShown(id)
            assertEquals("a stale acknowledgement", ComposerMessage.CannotSendHere, vm.state.value.message)
        }
        frames(second + 4_100)
        interleave = null
        val replaced = rule.mainClock.currentTime
        assertEquals(3, acknowledged.size)
        frames(replaced + 3_500)
        assertEquals(ComposerMessage.CannotSendHere, vm.state.value.message)
        assertEquals(1, shown(sendHere))
        assertEquals(3, acknowledged.size)
        frames(replaced + 4_300)
        assertEquals(4, acknowledged.size)
        assertNull(vm.state.value.message)
        assertEquals(0, shown(sendHere))
    }

    /** The same refusal coming back after it was acknowledged is a new presentation: timed and acknowledged again. */
    @Test fun sameMessageFillingAnEmptiedSlotIsTimedAgain() {
        val vm = model(io = Dispatchers.Unconfined)
        val acknowledged = mutableListOf<Long>()
        setModel(vm) { id ->
            acknowledged += id
            vm.messageShown(id)
        }
        await("loaded") { vm.state.value.loaded }
        focus("composer-text")
        key(KeyEvent.KEYCODE_F)
        idle(400)
        await("can send") { vm.state.value.canSend }
        rule.mainClock.autoAdvance = false
        fake.answer = SendOutcome.NoFreeName
        repeat(2) { round ->
            rule.runOnUiThread { vm.send() }
            frames()
            val start = rule.mainClock.currentTime
            assertEquals(1, shown(noName))
            frames(start + 3_800)
            assertEquals(round, acknowledged.size)
            frames(start + 4_200)
            assertEquals(round + 1, acknowledged.size)
            assertNull(vm.state.value.message)
            assertEquals(0, shown(noName))
        }
        assertEquals("two presentations, two ids", 2, acknowledged.toSet().size)
    }

    @Test fun schedulePickerOffersAChoiceWithoutSending() {
        setScreen(fogState, field(FOG))
        startCustomTime(3, 26)
        chooseHour(13, 30)
        rule.onNodeWithText("Choose a time at least a minute from now.").assertIsDisplayed()
        assertTrue(calls.isEmpty())
        rule.onNodeWithText("In an hour").assertIsDisplayed()
        rule.onNodeWithText("Pick date and time").assertIsDisplayed()
        rule.onNodeWithText("Tomorrow morning").performClick()
        rule.onNodeWithText("Tomorrow morning").assertDoesNotExist()
        assertTrue(calls.single().startsWith("time:"))
        assertEquals(9, OffsetDateTime.parse(calls.single().removePrefix("time:")).hour)
    }

    @Test fun scheduleUnavailableWithSpokenReasonForADraft() {
        setScreen(fogState.copy(draft = true), field(FOG))
        val disabled = node("composer-time").assertIsNotEnabled()
        assertEquals("Drafts cannot be scheduled. Switch to Public to choose a time.",
            disabled.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
    }

    @Test fun scheduleNeverOfferedOnAnUpdate() {
        setScreen(existing, field(FOG))
        node("composer-time").assertDoesNotExist()
        node("composer-send").assertIsEnabled()
    }

    @Test fun scheduleExpiredCannotBecomeSendNow() {
        setScreen(fogState.copy(dueAt = friday.minusMinutes(1).toOffsetDateTime()), field(FOG))
        node("composer-send").assertIsNotEnabled()
        rule.onNodeWithText("Choose a time at least a minute from now.").assertIsDisplayed()
        rule.target("Remove time").assertTarget48().performClick()
        assertEquals(listOf("time:null"), calls)
    }

    private fun startCustomTime(month: Int, date: Int, restoration: StateRestorationTester? = null) {
        node("composer-time").assertTarget48().performClick()
        rule.onNodeWithText("Pick date and time").performClick()
        rule.runOnIdle {
            val picker = org.robolectric.shadows.ShadowDialog.getLatestDialog() as android.app.DatePickerDialog
            val min = java.time.Instant.ofEpochMilli(picker.datePicker.minDate)
            assertEquals(friday.toLocalDate(), min.atZone(java.time.ZoneId.systemDefault()).toLocalDate())
            picker.updateDate(2027, month - 1, date)
        }
        restoration?.emulateSavedInstanceStateRestore()
        rule.runOnIdle {
            val picker = org.robolectric.shadows.ShadowDialog.getLatestDialog() as android.app.DatePickerDialog
            assertEquals(month, picker.datePicker.month + 1)
            assertEquals(date, picker.datePicker.dayOfMonth)
            picker.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        }
        rule.waitForIdle()
    }

    private fun chooseHour(hour: Int, minute: Int, restoration: StateRestorationTester? = null) {
        rule.runOnIdle {
            val picker = org.robolectric.shadows.ShadowDialog.getLatestDialog() as android.app.TimePickerDialog
            picker.updateTime(hour, minute)
        }
        restoration?.emulateSavedInstanceStateRestore()
        rule.runOnIdle {
            val picker = org.robolectric.shadows.ShadowDialog.getLatestDialog() as android.app.TimePickerDialog
            picker.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        }
        rule.waitForIdle()
    }

    @Test fun schedulePickersKeepInProgressChangesAcrossRotation() {
        val restore = StateRestorationTester(rule)
        val body = field(FOG)
        restore.setContent { WpisnikTheme { Screen(fogState, body) } }
        startCustomTime(5, 14, restore)
        chooseHour(22, 47, restore)
        assertEquals(listOf("time:2027-05-14T22:47+02:00"), calls)
    }

    @Test fun scheduleCannotPickAnHourSkippedByTheClockChange() {
        setScreen(fogState, field(FOG))
        startCustomTime(3, 28)
        chooseHour(2, 30)
        rule.onNodeWithText("The clocks change then. Choose a different time.").assertIsDisplayed()
        assertTrue(calls.isEmpty())
    }

    @Test fun scheduleOverlapNamesBothOffsetsAndLetsTheWriterPickTheLaterOne() {
        setScreen(fogState, field(FOG))
        startCustomTime(10, 31)
        chooseHour(2, 30)
        assertTrue(calls.isEmpty())
        rule.onNodeWithText("UTC+02:00", substring = true).assertIsDisplayed()
        rule.onNodeWithText("UTC+01:00", substring = true).performClick()
        assertEquals(listOf("time:2027-10-31T02:30+01:00"), calls)
    }

    @Test fun scheduleCancellingTheCustomPickerKeepsTheOriginalChoice() {
        val selected = friday.plusDays(2).toOffsetDateTime()
        setScreen(fogState.copy(dueAt = selected), field(FOG))
        startCustomTime(4, 2)
        rule.runOnIdle { org.robolectric.shadows.ShadowDialog.getLatestDialog().cancel() }
        rule.onNodeWithText("Pick date and time").assertIsDisplayed()
        assertTrue(calls.isEmpty())
    }

    @Test fun aMinuteTickExpiresAChosenTimeWithoutEditingOrReopeningThePost() {
        var now = friday
        val body = field(FOG)
        val state = fogState.copy(dueAt = friday.plusMinutes(1).plusSeconds(10).toOffsetDateTime())
        rule.setContent {
            WpisnikTheme {
                Screen(state, body, clock = { pl.rycerz.wpisnik.ui.deliveryClock(read = { now }) })
            }
        }
        node("composer-send").assertIsEnabled()
        rule.runOnIdle {
            now = friday.plusMinutes(1)
            view.context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_TIME_TICK))
        }
        node("composer-send").assertIsNotEnabled()
        rule.onNodeWithText("Choose a time at least a minute from now.").assertIsDisplayed()
        assertTrue(calls.isEmpty())
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi", fontScale = 2f)
    fun goldenScheduleLeavePolish() {
        val body = field(FERRY)
        rule.setContent {
            WpisnikTheme(dark = false, dynamicColor = false) {
                Screen(polish.copy(dueAt = friday.plusHours(1).toOffsetDateTime()), body)
                RemoveTimeQuestion({ calls += "stay" }) { calls += "leave" }
            }
        }
        rule.assertNamedDialog("Usunąć godzinę i zamknąć?")
        rule.captureWindows("composer-time-leave-pl-large")
        rule.target("Pisz dalej").performScrollTo().assertTarget48().assertIsDisplayed()
        rule.target("Usuń godzinę i zamknij").performScrollTo().assertTarget48().performClick()
        assertEquals(listOf("leave"), calls)
    }

    @Test fun goldenScheduleChoices() {
        setScreen(fogState, field(FOG))
        node("composer-time").performClick()
        rule.onNodeWithText("This evening").assertTarget48().assertIsDisplayed()
        rule.captureWindows("composer-time-options")
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi", fontScale = 2f)
    fun goldenScheduleChoicesPolish() {
        setScreen(polish, field(FERRY))
        node("composer-time").performClick()
        rule.captureWindows("composer-time-options-pl-large")
        rule.onNodeWithText("Wybierz datę i godzinę").performScrollTo().assertTarget48().assertIsDisplayed()
        assertScheduleLabelsWhole()
    }

    @Test fun goldenScheduleSelected() {
        rule.shot("composer-time-selected") {
            Screen(fogState.copy(dueAt = friday.plusDays(1).withHour(9).withMinute(0).toOffsetDateTime()), field(FOG))
        }
        node("composer-send").assertIsEnabled().performClick()
        assertEquals(listOf("send"), calls)
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi", fontScale = 2f)
    fun goldenScheduleSelectedPolish() {
        rule.shot("composer-time-selected-pl-large", dark = true) {
            Screen(polish.copy(dueAt = friday.plusDays(1).toOffsetDateTime()), field(FERRY))
        }
        node("composer-send").assertIsEnabled().assertIsDisplayed()
        rule.target("Usuń godzinę").assertTarget48().assertIsDisplayed()
        assertScheduleLabelsWhole()
    }

    private fun assertScheduleLabelsWhole() {
        rule.assertTextsWhole(
            Preview(hasText(FERRY_TITLE) and hasAnyAncestor(hasTestTag("composer-title-line")), FERRY_TITLE, lines = 1),
        )
    }

    @Test @Config(qualifiers = "w760dp-h360dp-land-xhdpi")
    fun goldenScheduleExpiredLandscape() {
        rule.shot("composer-time-expired-land") {
            Screen(fogState.copy(dueAt = friday.toOffsetDateTime()), field(FOG))
        }
        node("composer-send").assertIsNotEnabled()
        rule.target("Remove time").assertTarget48().assertIsDisplayed()
    }


    @Test @Config(qualifiers = "w760dp-h360dp-land-xhdpi")
    fun formattingInLandscapeLeavesBothThePostAndSendReachable() {
        setScreen(fogState.copy(formatted = true), field(FOG))
        node("composer-text").assertIsDisplayed()
        for (name in listOf("Bold", "Quote")) rule.target(name).assertTarget48().assertIsDisplayed()
        node("composer-send").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w360dp-h400dp-xhdpi", fontScale = 2f)
    fun formattingWithLargePolishTextAndATimeKeepsTheEditorReachable() {
        setScreen(polish.copy(formatted = true, dueAt = friday.plusDays(1).toOffsetDateTime()), field("Prom"))
        assertWholeEditingLine()
        for (name in listOf("Pogrubienie", "Cytat", "Usuń godzinę")) rule.target(name).assertTarget48().assertIsDisplayed()
        node("composer-send").assertIsDisplayed()
    }
}
