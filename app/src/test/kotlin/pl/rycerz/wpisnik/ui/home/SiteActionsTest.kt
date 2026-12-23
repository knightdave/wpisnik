package pl.rycerz.wpisnik.ui.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import java.time.OffsetDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.post.PostDate
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostLinkFacts
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.OutboxItem
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.outbox.Queued
import pl.rycerz.wpisnik.ui.ActionMessage
import pl.rycerz.wpisnik.ui.OpenMessage
import pl.rycerz.wpisnik.ui.assertNamedDialog
import pl.rycerz.wpisnik.ui.assertTarget48
import pl.rycerz.wpisnik.ui.assertTextsWhole
import pl.rycerz.wpisnik.ui.captureWindows
import pl.rycerz.wpisnik.ui.composer.OpenNotice
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.target
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class SiteActionsTest {
    @get:Rule val rule = createComposeRule()
    private val whenWritten = OffsetDateTime.parse("2026-12-13T10:00:00Z")
    private val title = "Weather at the pier"
    private val address = "https://blog.example.org/notes/weather/"
    private val post = PostMeta("posts/weather.md", "1".repeat(40), title, "Low tide just before six.",
        whenWritten.toInstant().toEpochMilli(), "en", emptyList(), 0, false, link = PostLinkFacts(PostDate.format(whenWritten, "iso-offset")))
    private val home = HomeState("blog.example.org", listOf(post))
    private val calls = mutableListOf<String>()
    private var visible by mutableStateOf(true)

    private fun conflict(
        delete: Boolean = false, blob: String = "2".repeat(40), waiting: Boolean = false, path: String = post.path,
    ): HomeState {
        val stale = Attention.Stale(path, blob, existing = true, actualMode = 0x81a4)
        val state = if (waiting) OutboxState.Waiting(10_000) else OutboxState.NeedsAttention(stale)
        val queued = Queued(title, post.path, whenWritten, "edit", Destination("git@git.example.org:sample/blog.git", "main"),
            attempted = false, deleting = delete)
        val item = OutboxItem("local", 1, PostDraft(post.text, "posts", title = title, language = "en"),
            queued, state, editing = true)
        val rows = onPhoneRows(listOf(item), false, null, { _, _ -> false }, 0L)
        return home.copy(outbox = rows, online = false, undo = if (waiting) UndoOffer(item.id, 10_000, delete) else null)
    }

    @Composable private fun Page(state: HomeState, notice: OpenNotice? = null, phone: Boolean = state.outbox.isNotEmpty()) {
        if (!visible) return
        HomeScreen(
            state, {}, {}, {}, {}, {}, {}, {}, whenWritten.toLocalDate(),
            onOutboxTap = {}, onOutboxAction = {}, onOutboxEdit = {}, onOutboxDiscard = {},
            onAuthorSave = { _, _, _ -> }, onAuthorDismiss = {}, onUndo = { calls += "Undo" },
            phone = phone,
            onPost = { calls += "Edit" }, address = { address }, onVisit = { calls += it },
            onDelete = { calls += "Delete" }, onResolve = { _, result -> calls += result.name },
            postNotice = {
                ActionMessage(state, edit = { id, _ -> calls += "Edit $id" }) { calls += "Close" }
                if (notice != null) OpenMessage(notice, { calls += "Close" }, { calls += "Retry" })
            },
        )
    }

    private fun show(state: HomeState, dark: Boolean = false) {
        rule.setContent { WpisnikTheme(dark = dark, dynamicColor = false) { Page(state) } }
    }

    private fun option(text: String) = rule.onNode(hasText(text) and hasClickAction() and hasAnyAncestor(isPopup()))
    private fun menu() = rule.onNodeWithTag("post-menu").assertTarget48().performSemanticsAction(SemanticsActions.OnClick)
    // By its action, not a press: a press leaves a fading mark in the next picture.
    private fun tap(text: String) = rule.target(text).assertTarget48().performSemanticsAction(SemanticsActions.OnClick)
    private fun capture(name: String) {
        rule.captureWindows(name)
        visible = false
        rule.waitForIdle()
    }

    private fun openNotice(
        name: String, notice: OpenNotice, message: String, action: String, close: String, dark: Boolean = false,
    ) {
        val state = home.copy(posts = listOf(post.copy(title = "Low tide", text = "")))
        rule.shot(name, dark = dark) { Page(state, notice) }
        rule.onNodeWithText(message).assertIsDisplayed()
        rule.assertTextsWhole()
        rule.target(action).assertTarget48().performClick()
        rule.target(close).assertTarget48().performClick()
        assertEquals(listOf("Retry", "Close"), calls)
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun openNoticeChangedAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        openNotice(
            "home-site-changed-pl-large", OpenNotice.Changed,
            "Wpis się zmienił. Odśwież listę i spróbuj ponownie.", "Odśwież wpisy", "Zamknij",
        )
    }

    @Test @Config(qualifiers = "w760dp-h360dp-land-xhdpi")
    fun openNoticeChangedInLandscape() {
        RuntimeEnvironment.setFontScale(2f)
        openNotice(
            "home-site-changed-land-dark", OpenNotice.Changed,
            "This post changed. Refresh the list and try again.", "Refresh posts", "Close", dark = true,
        )
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun openNoticeUnavailableAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        openNotice(
            "home-site-unavailable-pl-large", OpenNotice.Unavailable, "Nie udało się otworzyć wpisu.", "Ponów", "Zamknij",
        )
    }

    @Test fun openNoticeUnavailable() {
        openNotice("home-site-unavailable", OpenNotice.Unavailable, "Could not open this post.", "Retry", "Close")
    }

    @Test @Config(qualifiers = "pl-w760dp-h360dp-land-xhdpi")
    fun openNoticeWaitsForUndoAndStillOffersRefresh() {
        RuntimeEnvironment.setFontScale(2f)
        val offer = UndoOffer("other", 10_000, deleting = true)
        var state by mutableStateOf(
            home.copy(posts = listOf(post.copy(title = "Low tide", text = "")), online = false, undo = offer),
        )
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Page(state, OpenNotice.Changed) } }
        rule.target("Cofnij").assertTarget48().assertIsDisplayed()
        rule.onNodeWithText("Odśwież wpisy").assertDoesNotExist()
        rule.assertTextsWhole()
        rule.runOnIdle { state = state.copy(undo = null) }
        rule.onNodeWithText("Cofnij").assertDoesNotExist()
        rule.target("Odśwież wpisy").assertTarget48().performClick()
        assertEquals(listOf("Retry"), calls)
    }

    private fun uncertain(delete: Boolean): HomeState {
        val item = OutboxItem("local", 1, PostDraft(post.text, "posts", title = title),
            Queued(title, post.path, whenWritten, "edit", Destination("git@git.example.org:sample/blog.git", "main"),
                attempted = true, deleting = delete),
            OutboxState.NeedsAttention(Attention.Uncertain(post.path)), editing = true)
        return home.copy(outbox = onPhoneRows(listOf(item), false, null, { _, _ -> false }, 0L))
    }

    @Test fun uncertainUpdateAsksAboutTheChanges() {
        show(uncertain(delete = false))
        rule.onNodeWithText("Check the post on the site. If it shows your changes, discard the local edit. If it still shows the old version, send the update again.").assertIsDisplayed()
        rule.target("More options").performSemanticsAction(SemanticsActions.OnClick)
        tap("Discard")
        rule.assertNamedDialog("Discard local changes?")
        rule.onNodeWithText("This removes the edit from this phone. The update may already be on the site. This will not undo it.").assertIsDisplayed()
        capture("home-site-uncertain-update")
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun uncertainDeleteAsksAboutTheOriginalPost() {
        show(uncertain(delete = true))
        rule.onNodeWithText("Sprawdź stronę. Jeśli wpisu już nie ma, usuń zlecenie z telefonu. Jeśli nadal widzisz pierwotny wpis, wyślij zlecenie usunięcia ponownie.").assertIsDisplayed()
        rule.target("Więcej opcji").performSemanticsAction(SemanticsActions.OnClick)
        tap("Usuń z telefonu")
        rule.assertNamedDialog("Usunąć zlecenie z telefonu?")
        rule.onNodeWithText("Zlecenie zniknie z telefonu. Jeśli wpis został już usunięty ze strony, ta czynność go nie przywróci.").assertIsDisplayed()
        capture("home-site-uncertain-delete-pl")
    }

    @Test fun pressingThePaddingShowsFeedbackAcrossTheSiteRow() {
        show(home)
        val row = rule.onNodeWithTag("post-row", useUnmergedTree = true)
        val before = row.captureToImage().toPixelMap()
        row.performTouchInput { down(Offset(10f, height - 12f)) }
        rule.mainClock.advanceTimeBy(300)
        val pressed = row.captureToImage().toPixelMap()
        row.performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(listOf("Edit"), calls)
        assertTrue("the row shows a press outside its title", before[10, before.height - 12] != pressed[10, pressed.height - 12])
    }

    @Test fun draggingFromThePaddingDoesNotFlashAPressOrOpenThePost() {
        val posts = List(12) { post.copy(path = "posts/$it.md") }
        show(home.copy(posts = posts))
        val row = rule.onAllNodesWithTag("post-row", useUnmergedTree = true)[0]
        val before = row.captureToImage().toPixelMap()
        rule.mainClock.autoAdvance = false
        try {
            row.performTouchInput { down(Offset(10f, height - 12f)) }
            rule.mainClock.advanceTimeBy(48)
            val held = row.captureToImage().toPixelMap()
            row.performTouchInput {
                moveBy(Offset(0f, -viewConfiguration.touchSlop * 2))
                up()
            }
            assertEquals("a scroll starts without a ripple", before[10, before.height - 12], held[10, held.height - 12])
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitForIdle()
        assertTrue(calls.isEmpty())
    }

    @Test fun siteMenuAndLinkAreExplicit() {
        show(home)
        menu()
        option("Edit").assertIsDisplayed().assertTarget48()
        option("Delete").assertIsDisplayed().assertTarget48()
        option("Open on site").assertIsDisplayed().assertTarget48()
        assertTrue(calls.isEmpty())
        rule.captureWindows("home-site-menu")
        option("Open on site").performClick()
        assertEquals(listOf(address), calls)
        menu()
        option("Edit").performClick()
        assertEquals(listOf(address, "Edit"), calls)
    }

    @Test fun draftsDoNotOfferAPublicLinkEvenWhenMarkedSent() {
        show(home.copy(posts = listOf(post.copy(draft = true)), sentPaths = setOf(post.path)), dark = true)
        rule.onNodeWithText("Open on site").assertDoesNotExist()
        menu()
        rule.onNodeWithText("Open on site").assertDoesNotExist()
        option("Edit").assertIsDisplayed()
        option("Delete").assertIsDisplayed()
        capture("home-site-draft-menu-dark")
    }

    @Test fun sentLinkActsWithoutOpeningTheEditor() {
        rule.shot("home-site-sent") { Page(home.copy(sentPaths = setOf(post.path))) }
        assertTrue(calls.isEmpty())
        val click = requireNotNull(rule.target("Open on site").assertTarget48().fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        rule.runOnUiThread { click(); click() }
        assertEquals(listOf(address), calls)
    }

    @Test fun deleteTracksTheNamedVersion() {
        var current by mutableStateOf(home)
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Page(current) } }
        menu()
        tap("Delete")
        rule.assertNamedDialog("Delete this post?")
        rule.target("Cancel").assertTarget48()
        rule.target("Delete").assertTarget48()
        rule.captureWindows("home-site-delete")
        current = home.copy(posts = listOf(post.copy(blobId = "3".repeat(40))))
        rule.onNode(isDialog()).assertDoesNotExist()
        assertTrue(calls.isEmpty())
    }

    @Test fun undoAfterChoosingDelete() {
        rule.shot("home-site-delete-undo") { Page(conflict(delete = true, waiting = true)) }
        rule.onNodeWithText("Will delete when online").assertIsDisplayed()
        rule.target("Undo").assertTarget48().performClick()
        assertEquals(listOf("Undo"), calls)
    }

    @Test fun changedDeletionCanOnlyBeCancelled() {
        show(conflict(delete = true))
        tap("Resolve")
        rule.onNodeWithText("Keep as a new post").assertDoesNotExist()
        rule.onNodeWithText("Overwrite the site version").assertDoesNotExist()
        rule.captureWindows("home-site-changed-delete")
        tap("Cancel deletion")
        assertEquals(listOf("DropMine"), calls)
    }

    @Test fun decisionOnlyAppliesToTheVersionThatPromptedIt() {
        var current by mutableStateOf(conflict())
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Page(current) } }
        rule.captureWindows("home-site-conflict")
        tap("Resolve")
        rule.assertNamedDialog("Post changed on the site")
        for (text in listOf("Keep as a new post", "Drop my changes", "Overwrite the site version")) {
            rule.target(text).assertIsDisplayed().assertTarget48()
        }
        rule.captureWindows("home-site-resolve")
        current = conflict(blob = "3".repeat(40))
        rule.onNode(isDialog()).assertDoesNotExist()
        assertTrue(calls.isEmpty())
        tap("Resolve")
        val click = requireNotNull(rule.target("Overwrite the site version").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        rule.runOnUiThread { click(); click() }
        assertEquals(listOf("Overwrite"), calls)
    }

    @Test fun droppingChangesRequiresConfirmationForThatVersionOnly() {
        var current by mutableStateOf(conflict())
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Page(current) } }
        tap("Resolve")
        tap("Drop my changes")
        assertTrue(calls.isEmpty())
        rule.assertNamedDialog("Discard local changes?")
        rule.captureWindows("home-site-discard-changes")
        tap("Cancel")
        rule.assertNamedDialog("Post changed on the site")
        tap("Drop my changes")
        current = conflict(blob = "3".repeat(40))
        rule.onNode(isDialog()).assertDoesNotExist()
        assertTrue(calls.isEmpty())
        tap("Resolve")
        tap("Drop my changes")
        val click = requireNotNull(rule.target("Discard").assertTarget48().fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        rule.runOnUiThread { click(); click() }
        assertEquals(listOf("DropMine"), calls)
    }

    @Test fun changedPhotoNamesTheFileAndOffersEdit() {
        val path = "public/media/pier.webp"
        rule.shot("home-site-photo-changed") { Page(conflict(path = path)) }
        rule.onNodeWithText(path).assertIsDisplayed()
        rule.target("Edit").assertIsDisplayed().assertTarget48()
        rule.onNodeWithText("Resolve").assertDoesNotExist()
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun photoConflictAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        val path = "public/media/pier.webp"
        rule.shot("home-site-photo-changed-pl-large", dark = true) { Page(conflict(path = path)) }
        rule.target("Edytuj").performScrollTo().assertIsDisplayed().assertTarget48()
        rule.onNodeWithText(path).performScrollTo().assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun failedCopyAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        val state = conflict()
        val row = state.outbox.single()
        val failure = CopyFailure(row.id, row.reason as Attention.Stale)
        show(state.copy(actionMessage = R.string.home_conflict_copy, failedCopy = failure), dark = true)
        rule.assertNamedDialog("Nie udało się utworzyć wpisu")
        rule.captureWindows("home-site-copy-pl-large")
        rule.target("Zamknij").performScrollTo().assertIsDisplayed().assertTarget48()
        rule.target("Edytuj").performScrollTo().assertIsDisplayed().assertTarget48()
        tap("Edytuj")
        assertEquals(listOf("Close", "Edit local"), calls)
    }

    @Test fun failedCopyOnlyReopensTheConflictThatWasShown() {
        val failed = conflict().outbox.single()
        val newer = conflict(blob = "3".repeat(40))
        show(newer.copy(actionMessage = R.string.home_conflict_copy,
            failedCopy = CopyFailure(failed.id, failed.reason as Attention.Stale)))
        rule.onNodeWithText("Edit").assertDoesNotExist()
        rule.onNodeWithText("Could not make a new post", substring = true).assertDoesNotExist()
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun failedActionAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-site-action-pl-large") { Page(home.copy(actionMessage = R.string.home_action_failed)) }
        rule.onNodeWithText("Nie udało się zapisać wyboru. Sprawdź wpis i spróbuj ponownie.").assertIsDisplayed()
        rule.assertTextsWhole()
        rule.target("Zamknij").assertTarget48().performClick()
        assertEquals(listOf("Close"), calls)
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun siteMenuAndDeleteAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        show(home)
        menu()
        for (text in listOf("Edytuj", "Otwórz na stronie", "Usuń ze strony")) {
            option(text).assertIsDisplayed().assertTarget48()
        }
        rule.captureWindows("home-site-menu-pl-large")
        tap("Usuń ze strony")
        rule.assertNamedDialog("Usunąć ten wpis ze strony?")
        rule.captureWindows("home-site-delete-pl-large")
        for (text in listOf("Anuluj", "Usuń ze strony")) {
            rule.target(text).performScrollTo().assertIsDisplayed().assertTarget48()
        }
        tap("Anuluj")
        assertTrue(calls.isEmpty())
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun sentLinkAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-site-sent-pl-large") { Page(home.copy(sentPaths = setOf(post.path))) }
        rule.target("Otwórz na stronie").assertIsDisplayed().assertTarget48()
        tap("Otwórz na stronie")
        assertEquals(listOf(address), calls)
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun offlineDeletionAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("home-site-delete-undo-pl-large") { Page(conflict(delete = true, waiting = true)) }
        rule.onNodeWithText("Wpis zostanie usunięty po połączeniu z siecią").assertIsDisplayed()
        rule.target("Cofnij").assertIsDisplayed().assertTarget48().performClick()
        assertEquals(listOf("Undo"), calls)
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun changedDeletionAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        show(conflict(delete = true))
        rule.target("Rozwiąż").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        rule.assertNamedDialog("Wpis zmienił się na stronie")
        rule.captureWindows("home-site-changed-delete-pl-large")
        rule.target("Anuluj usuwanie").performScrollTo().assertIsDisplayed().assertTarget48()
        tap("Anuluj usuwanie")
        assertEquals(listOf("DropMine"), calls)
    }

    @Test fun busyActionsIgnoreAnotherTap() {
        var phone by mutableStateOf(false)
        val busy = conflict().copy(working = setOf("local", post.deleteKey()))
        rule.setContent { WpisnikTheme { Page(busy, phone = phone) } }
        rule.onNodeWithTag("post-menu").assertContentDescriptionEquals("Options for $title").assertIsNotEnabled().performClick()
        phone = true
        rule.target("Resolve").assertIsNotEnabled().performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
        assertTrue(calls.isEmpty())
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun conflictChoicesRemainReachableAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        show(conflict(), dark = true)
        rule.captureWindows("home-site-conflict-pl-large-dark")
        rule.target("Rozwiąż").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        rule.assertNamedDialog("Wpis zmienił się na stronie")
        rule.captureWindows("home-site-resolve-pl-large-dark")
        for (text in listOf("Zachowaj jako nowy wpis", "Odrzuć moje zmiany", "Nadpisz wersję na stronie")) {
            rule.target(text).performScrollTo().assertIsDisplayed().assertTarget48()
        }
        rule.captureWindows("home-site-resolve-pl-large-dark-end")
        rule.target("Odrzuć moje zmiany").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        rule.assertNamedDialog("Usunąć zmiany z telefonu?")
        rule.captureWindows("home-site-discard-changes-pl-large-dark")
        for (text in listOf("Anuluj", "Usuń z telefonu")) {
            rule.target(text).performScrollTo().assertIsDisplayed().assertTarget48()
        }
        capture("home-site-discard-changes-pl-large-dark-end")
        assertTrue(calls.isEmpty())
    }
}
