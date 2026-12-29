package pl.rycerz.wpisnik.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.font.FontFamily
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.robolectric.RuntimeEnvironment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.ui.assertDialogTitleWhole
import pl.rycerz.wpisnik.ui.assertInsidePanel
import pl.rycerz.wpisnik.ui.assertNamedDialog
import pl.rycerz.wpisnik.ui.hairlines
import pl.rycerz.wpisnik.ui.assertSharedDialog
import pl.rycerz.wpisnik.ui.assertTextsWhole
import pl.rycerz.wpisnik.ui.assertTouching
import pl.rycerz.wpisnik.ui.insetRules
import pl.rycerz.wpisnik.ui.parts.textLayout
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.PhotoAccess
import pl.rycerz.wpisnik.ui.assertTarget48
import pl.rycerz.wpisnik.ui.captureWindows
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.target
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme
import pl.rycerz.wpisnik.ui.windowShot

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class SettingsScreenTest {
    @get:Rule val rule = createComposeRule()
    private val s = SettingsState("blog.example.org", "git.example.org", RemoteAddress.Kind.SSH, 2, null, false, listOf("en", "pl"), "pl",
        Identity("Ola", "ola@example.invalid"), false, 2048, 50)
    private val changed = HostKeyStore.Mismatch(HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43)),
        HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "B".repeat(43)))
    private val challenge = HostKeyStore.Challenge(changed.offered, HostKeyStore.Verdict.Changed(changed.pinned), 7)
    private fun screen(
        st: SettingsState,
        calls: MutableList<String> = mutableListOf(),
    ) = @Composable {
        SettingsScreen(
            st,
            onBack = {},
            onSignIn = { calls += "signin" },
            onFolders = { calls += "folders" },
            onTrustNewKey = { calls += "trust:${it.offered.fingerprint}#${it.observation}" },
            onToggleStartFormatted = { calls += "formatting" },
            onLanguage = { calls += "language:$it" },
            onOpenAuthor = {},
            onCancelAuthor = {},
            onSaveAuthor = { _, _, _ -> },
            onToggleDynamicColor = { calls += "dynamic" },
            onPhotoSize = { calls += "photo:$it" },
            onPhotoCount = { calls += "count:$it" },
            onForgetPhotos = { access, path -> calls += "forget:" + (path ?: access.revision) },
            onSavedCopies = if (st.folderPhotos.isEmpty()) null else ({ calls += "copies" }),
        )
    }

    private val storage = "https://storage.example.org"
    private val photoAccess = PhotoAccess("endpoint", "https://git.example.org", "0", setOf(storage), setOf(storage),
        revision = "approved")

    @Test fun forgetPhotoAccessNamesTheApprovedStorageServer() {
        val calls = mutableListOf<String>()
        val label = "Forget photo access"
        setLight(screen(s.copy(photos = photoAccess), calls))
        rule.onNodeWithText(storage, useUnmergedTree = true).assertIsDisplayed()
        rule.target(label).assertTarget48().performSemanticsAction(SemanticsActions.OnClick)
        rule.assertNamedDialog("Forget photo access for blog.example.org?")
        rule.onNode(hasText(storage) and hasAnyAncestor(isDialog()), useUnmergedTree = true).assertIsDisplayed()
        rule.captureWindows("settings-forget-photos")
        inDialog("Cancel").assertTarget48().performClick()
        assertTrue(calls.isEmpty())
        rule.target(label).performClick()
        inDialog(label).assertTarget48().performClick()
        assertEquals(listOf("forget:approved"), calls)
    }

    @Test fun aFolderPermissionAndTheLocalLibraryHaveSeparateActions() {
        val calls = mutableListOf<String>()
        val path = "writing/photos"
        val grant = photoAccess.copy(allowed = setOf(storage, "$storage/signed"), revision = "folder")
        setLight(screen(s.copy(photos = photoAccess, folderPhotos = mapOf(path to grant)), calls))
        rule.onNodeWithText("$path\n$storage", useUnmergedTree = true).assertIsDisplayed()
        rule.captureWindows("settings-saved-copies")
        rule.target("Forget photo access for this folder").assertTarget48().performClick()
        rule.assertNamedDialog("Forget photo access for this folder?")
        inDialog("Forget photo access").assertTarget48().performClick()
        rule.target("Saved copies").assertTarget48().performClick()
        assertEquals(listOf("forget:$path", "copies"), calls)
    }

    @Test fun golden() = rule.shot("settings") { screen(s)() }
    @Test fun goldenDark() = rule.shot("settings-dark", dark = true) { screen(s)() }
    @Test fun goldenKeyChangedRow() = rule.shot("settings-key-changed-row") {
        screen(s.copy(keyChanged = changed, keyChallenge = challenge))()
    }

    private fun openChangedKey() {
        setLight(screen(s.copy(keyChanged = changed, keyChallenge = challenge)))
        rule.target("The server\'s key changed").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("Trust new key").assertIsDisplayed()
    }

    @Test fun goldenKeyChangedDialog() {
        openChangedKey()
        rule.captureWindows("settings-key-changed-dialog")
    }

    /**
     * The choice dialog is the shared WpisnikDialog (D.15). It is opened through the row's click action, not a press,
     * so no pressed row shows behind the scrim.
     */
    @Test fun goldenLanguageDialog() {
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { screen(s)() } }
        rule.target("Language").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("English").assertIsDisplayed()
        rule.captureWindows("settings-language-dialog")
    }

    @Test fun goldenAuthorDialog() = rule.windowShot("settings-author-dialog", hasTestTag("author-name")) {
        screen(s.copy(authorEdit = AuthorEdit(1, s.author)))()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPolish() = rule.shot("settings-pl") { screen(s)() }

    /** The language dialog of [goldenLanguageDialog] in Polish: the shared dialog, every text whole, 48 dp choices and Cancel. */
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenLanguageDialogPolish() {
        setLight { screen(s)() }
        rule.target("Język").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("English").assertIsDisplayed()
        rule.captureWindows("settings-language-dialog-pl")
        rule.assertNamedDialog("Język")
        rule.assertDialogTitleWhole("Język")
        assertEquals(320f, rule.assertSharedDialog(colors!!.surfaceContainerLowest), 0.5f)
        for (choice in listOf("English", "Polski", "Brak")) inDialog(choice).assertTarget48()
        rule.assertInsidePanel("Anuluj")
        rule.assertTextsWhole()
    }

    /** The author dialog of [goldenAuthorDialog] in Polish. */
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenAuthorDialogPolish() {
        rule.windowShot("settings-author-dialog-pl", hasTestTag("author-name")) {
            colors = MaterialTheme.colorScheme
            screen(s.copy(authorEdit = AuthorEdit(1, s.author)))()
        }
        rule.assertNamedDialog("Autor")
        rule.assertDialogTitleWhole("Autor")
        assertEquals(320f, rule.assertSharedDialog(colors!!.surfaceContainerLowest), 0.5f)
        for (button in listOf("Anuluj", "Zapisz")) rule.assertInsidePanel(button)
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishSiteLine() {
        var site by mutableStateOf(s)
        rule.setContent { WpisnikTheme { screen(site)() } }
        rule.onNodeWithText("git.example.org, klucz SSH, 2 foldery").assertIsDisplayed()
        rule.onNodeWithText("Polski").assertIsDisplayed()
        rule.runOnIdle { site = s.copy(connection = RemoteAddress.Kind.HTTPS) }
        rule.onNodeWithText("git.example.org, HTTPS, 2 foldery").assertIsDisplayed()
    }
    @Test fun switchRowsNamesAndTargets() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { screen(s, calls)() } }
        rule.onNodeWithText("git.example.org, SSH key, 2 folders").assertIsDisplayed()
        rule.onNodeWithText("Polski").assertIsDisplayed()
        rule.target("Start with formatting on").assertTarget48().assertIsOff().performClick()
        rule.target("Dynamic color").assertTarget48().assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).performClick()
        rule.target("Back").assertTarget48()
        assertEquals(listOf("formatting", "dynamic"), calls)
    }
    @Test fun siteRowOpensSignInOrFolders() {
        val calls = mutableListOf<String>()
        var site by mutableStateOf(s)
        rule.setContent { WpisnikTheme { screen(site, calls)() } }
        rule.target("blog.example.org").assertTarget48().performClick()
        rule.target("Address and sign-in").assertTarget48().performClick()
        rule.target("blog.example.org").performClick()
        rule.target("Where posts go").assertTarget48().performClick()
        assertEquals(listOf("signin", "folders"), calls)

        rule.runOnIdle { site = s.copy(connection = RemoteAddress.Kind.HTTPS) }
        rule.onNodeWithText("git.example.org, HTTPS, 2 folders").assertIsDisplayed()
        rule.target("blog.example.org").performClick()
        rule.target("Address and sign-in").assertTarget48().performClick()
        assertEquals(listOf("signin", "folders", "signin"), calls)
    }
    @Test fun keyChangedDialogButtonsDoWhatTheySay() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { screen(s.copy(keyChanged = changed, keyChallenge = challenge), calls)() } }
        rule.target("The server's key changed").assertTarget48().performClick()
        rule.onNodeWithText("Now: SHA256:" + "B".repeat(43)).assertIsDisplayed()
        rule.assertNamedDialog("The server's key changed")
        rule.target("Cancel").assertTarget48().performClick()
        rule.onNodeWithText("Trust new key").assertDoesNotExist()
        assertEquals(emptyList<String>(), calls)
        rule.target("The server's key changed").performClick()
        rule.target("Trust new key").assertTarget48().performClick()
        assertEquals(listOf("trust:SHA256:" + "B".repeat(43) + "#7"), calls)
    }
    @Test fun aNewSightingDoesNotReplaceTheOpenDialog() {
        val calls = mutableListOf<String>()
        val current = mutableStateOf(s.copy(keyChanged = changed, keyChallenge = challenge))
        rule.setContent { WpisnikTheme { screen(current.value, calls)() } }
        rule.target("The server's key changed").performClick()
        val newer = changed.offered.copy(fingerprint = "SHA256:" + "C".repeat(43))
        rule.runOnIdle {
            current.value = current.value.copy(
                keyChanged = changed.copy(offered = newer),
                keyChallenge = challenge.copy(offered = newer, observation = 8),
            )
        }
        rule.onNodeWithText("Now: SHA256:" + "B".repeat(43)).assertIsDisplayed()
        rule.target("Trust new key").performClick()
        assertEquals(listOf("trust:SHA256:" + "B".repeat(43) + "#7"), calls)

        rule.target("The server's key changed").performClick()
        rule.runOnIdle { current.value = s.copy(connection = RemoteAddress.Kind.HTTPS) }
        rule.onNodeWithText("Trust new key").assertDoesNotExist()
    }

    @Test fun withoutAFreshSightingTheDialogAsksForOne() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { screen(s.copy(keyChanged = changed), calls)() } }
        rule.target("The server's key changed").performClick()
        rule.onNodeWithText("Wpisnik has not seen this key since it started", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Trust new key").assertDoesNotExist()
        rule.target("Close").assertTarget48().performClick()
        assertEquals(emptyList<String>(), calls)
    }
    @Test fun languageAndPhotoChoicesSendTheirValues() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { screen(s, calls)() } }
        rule.target("Language").performClick()
        rule.target("English").assertTarget48().performClick()
        rule.target("Language").performClick()
        rule.target("None").assertTarget48().performClick()
        rule.target("Photo size").performClick()
        rule.target("Medium, 1600 px").assertTarget48().performClick()
        rule.target("Photos in a post").performScrollTo().performClick()
        inDialog("Up to 100").assertTarget48().performClick()
        assertEquals(listOf("language:en", "language:null", "photo:1600", "count:100"), calls)
    }

    private var colors: ColorScheme? = null
    private fun setLight(content: @Composable () -> Unit) = rule.setContent {
        WpisnikTheme(dark = false, dynamicColor = false) { colors = MaterialTheme.colorScheme; content() }
    }
    private fun bounds(label: String): Rect = rule.target(label).fetchSemanticsNode().boundsInRoot
    private fun inDialog(label: String) = rule.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))

    // Rules stand only between the four groups (D.16): none between two rows of one group, one inset hairline before each label.
    @Test @Config(qualifiers = "w360dp-h1240dp-xhdpi") fun rulesOnlyBetweenGroups() {
        setLight { screen(s.copy(keyChanged = changed, keyChallenge = challenge))() }
        val site = listOf("blog.example.org", "The server's key changed").map(::bounds)
        val writing = listOf("Start with formatting on", "Language", "Author").map(::bounds)
        assertTouching("Site", site); assertTouching("Writing", writing)
        val density = rule.onRoot().fetchSemanticsNode().layoutInfo.density
        val image = rule.onRoot().captureToImage()
        val rules = image.insetRules(colors!!.outlineVariant, density)
        assertEquals("one rule before each of the three labels: $rules", 3, rules.size)
        // No other hairline anywhere, inset or full width: none above the first group, none under the last.
        assertEquals(rules, image.hairlines(colors!!.outlineVariant, density))
        rules.forEach { assertEquals("each rule is 1 dp: $it", with(density) { 1.dp.roundToPx() }, it.last - it.first + 1) }
        val text = { t: String -> rule.onNode(hasText(t) and isHeading()).fetchSemanticsNode().boundsInRoot }
        val between = listOf(site.last() to text("Writing"), writing.last() to text("Theme"), bounds("Dynamic color") to text("Photos"))
        rules.zip(between).forEach { (line, gap) ->
            assertTrue("rule $line between ${gap.first} and ${gap.second}", line.first >= gap.first.bottom - 0.5f && line.last < gap.second.top)
        }
    }
    @Test fun groupLabelsAreHeadings() {
        setLight { screen(s)() }
        val labels = rule.onAllNodes(isHeading()).fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].joinToString() }
        assertEquals(listOf("Site", "Writing", "Theme", "Photos"), labels)
        for (label in labels) {
            val node = rule.onNode(hasText(label) and isHeading()).performScrollTo()
            assertEquals(label, colors!!.primary, node.textLayout().layoutInput.style.color)
        }
    }
    // The choice dialog is the shared dialog: a heading, the choices in a selectable group, the one dialog button.
    @Test fun choiceDialogIsTheSharedDialog() {
        val calls = mutableListOf<String>()
        setLight { screen(s, calls)() }
        for ((row, choice) in listOf("Language" to "English", "Photo size" to "Small, 1280 px")) {
            rule.target(row).performClick()
            rule.onNode(hasText(row) and isHeading() and hasAnyAncestor(isDialog())).assertIsDisplayed()
            rule.assertNamedDialog(row)
            assertEquals(320f, rule.assertSharedDialog(colors!!.surfaceContainerLowest), 0.5f)
            rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup) and hasAnyAncestor(isDialog())).assertExists()
            val label = rule.onNode(hasText(choice) and hasAnyAncestor(isDialog()), useUnmergedTree = true)
            val style = label.textLayout().layoutInput.style
            assertEquals(16f, style.fontSize.value, 0f)                                        // bodyLarge
            assertEquals(colors!!.onSurface, style.color)
            rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true) and hasAnyAncestor(isDialog()))
                .assert(hasText(if (row == "Language") "Polski" else "Large, 2048 px"))
            inDialog("Cancel").assertTarget48().performClick()
            rule.onNode(isDialog()).assertDoesNotExist()
        }
        rule.target("Photo size").performClick(); inDialog("Small, 1280 px").assertTarget48().performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(listOf("photo:1280"), calls)
    }
    // At twice the font size in Polish the title stays whole and no dialog button leaves its dialog.
    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi") fun largePolishTitleAndDialogButtons() {
        RuntimeEnvironment.setFontScale(2f)
        var state by mutableStateOf(s.copy(keyChanged = changed, keyChallenge = challenge))
        rule.setContent { WpisnikTheme { screen(state)() } }
        val title = "Ustawienia"
        val layout = rule.onNodeWithText(title).textLayout()
        assertEquals(1, layout.lineCount); assertFalse(layout.isLineEllipsized(0)); assertEquals(title.length, layout.getLineEnd(0, visibleEnd = true))
        for (row in listOf("Język", "Rozmiar zdjęć", "Liczba zdjęć we wpisie")) {
            rule.target(row).performScrollTo().performClick()
            rule.assertNamedDialog(row); rule.assertDialogTitleWhole(row)
            rule.assertInsidePanel("Anuluj")
            inDialog("Anuluj").performClick(); rule.onNode(isDialog()).assertDoesNotExist()
        }
        val keyTitle = "Klucz serwera się zmienił"
        rule.target(keyTitle).performScrollTo().performClick()
        rule.assertNamedDialog(keyTitle); rule.assertDialogTitleWhole(keyTitle)
        for (button in listOf("Anuluj", "Zaufaj nowemu kluczowi")) rule.assertInsidePanel(button)
        inDialog("Anuluj").performClick(); rule.onNode(isDialog()).assertDoesNotExist()
        // Without a fresh sighting the dialog has only its closing button.
        rule.runOnIdle { state = state.copy(keyChallenge = null) }
        rule.target(keyTitle).performScrollTo().performClick()
        rule.assertDialogTitleWhole(keyTitle); rule.assertInsidePanel("Zamknij")
        inDialog("Zamknij").performClick(); rule.onNode(isDialog()).assertDoesNotExist()
        rule.runOnIdle { state = state.copy(photos = photoAccess, forgetFailed = true, siteName = "Zatoka") }
        rule.onNodeWithText("Dostęp do zdjęć jest nadal zapisany", substring = true, useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed()
        val forget = "Usuń dostęp do zdjęć"
        rule.target(forget).performScrollTo().performClick()
        val question = "Usunąć dostęp do zdjęć dla strony Zatoka?"
        rule.assertNamedDialog(question)
        rule.assertDialogTitleWhole(question)
        inDialog(forget).performScrollTo().assertTarget48().assertIsDisplayed()
        pressBack()
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.runOnIdle { state = state.copy(authorEdit = AuthorEdit(1, s.author)) }
        rule.assertNamedDialog("Autor"); rule.assertDialogTitleWhole("Autor")
        for (button in listOf("Anuluj", "Zapisz")) rule.assertInsidePanel(button)
    }
    // The author dialog names itself like every other dialog.
    @Test fun authorDialogIsNamed() {
        rule.setContent { WpisnikTheme { screen(s.copy(authorEdit = AuthorEdit(1, s.author)))() } }
        rule.assertNamedDialog("Author")
    }
    // The two fingerprints stand in one block on surfaceContainerHigh in the small monospace style (D.15).
    @Test fun keyChangedFingerprintsShareOneBlock() {
        openChangedKey()
        val before = rule.onNodeWithText("Before: SHA256:" + "A".repeat(43))
        val now = rule.onNodeWithText("Now: SHA256:" + "B".repeat(43))
        for (line in listOf(before, now)) {
            val style = line.textLayout().layoutInput.style
            assertEquals(12f, style.fontSize.value, 0f); assertEquals(FontFamily.Monospace, style.fontFamily)
        }
        val block = rule.onNodeWithTag("key-fingerprints", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        for (line in listOf(before, now)) {
            val b = line.fetchSemanticsNode().boundsInRoot
            assertTrue("$b inside $block", b.left >= block.left && b.right <= block.right && b.top >= block.top && b.bottom <= block.bottom)
        }
        val gap = now.fetchSemanticsNode().boundsInRoot.top - before.fetchSemanticsNode().boundsInRoot.bottom
        assertEquals("8 dp between the two entries", with(now.fetchSemanticsNode().layoutInfo.density) { 8.dp.toPx() }, gap, 1f)
        val sentence = rule.onNodeWithText("Trust the new key only if", substring = true).textLayout().layoutInput.style
        assertEquals(colors!!.onSurfaceVariant, sentence.color)
    }

    @Test fun languageRowHiddenWithoutLanguages() {
        rule.setContent { WpisnikTheme { screen(s.copy(languages = emptyList(), defaultLanguage = null))() } }
        rule.onNodeWithText("Language").assertDoesNotExist()
    }
}
