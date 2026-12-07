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
import pl.rycerz.wpisnik.ui.assertInsidePanel
import pl.rycerz.wpisnik.ui.assertSharedDialog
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
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.data.HostKeyStore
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
    private val s = SettingsState("blog.example.org", "git.example.org", 2, null, false, listOf("en", "pl"), "pl",
        Identity("Ola", "ola@example.invalid"), false, 2048)
    private val changed = HostKeyStore.Mismatch(HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "A".repeat(43)),
        HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:" + "B".repeat(43)))
    private val challenge = HostKeyStore.Challenge(changed.offered, HostKeyStore.Verdict.Changed(changed.pinned), 7)
    private fun screen(
        st: SettingsState,
        calls: MutableList<String> = mutableListOf(),
        keyDialogOpen: Boolean = false,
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
            keyDialogOpen = keyDialogOpen,
        )
    }

    @Test fun golden() = rule.shot("settings") { screen(s)() }
    @Test fun goldenDark() = rule.shot("settings-dark", dark = true) { screen(s)() }
    @Test fun goldenKeyChangedRow() = rule.shot("settings-key-changed-row") {
        screen(s.copy(keyChanged = changed, keyChallenge = challenge))()
    }

    @Test fun goldenKeyChangedDialog() = rule.windowShot("settings-key-changed-dialog", hasText("Trust new key")) {
        screen(s.copy(keyChanged = changed, keyChallenge = challenge), keyDialogOpen = true)()
    }

    /** The stock choice dialog stands on the dialog ground, like WpisnikDialog (D.15). */
    @Test fun goldenLanguageDialog() {
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { screen(s)() } }
        rule.target("Language").performClick()
        rule.onNodeWithText("English").assertIsDisplayed()
        rule.captureWindows("settings-language-dialog")
    }

    @Test fun goldenAuthorDialog() = rule.windowShot("settings-author-dialog", hasTestTag("author-name")) {
        screen(s.copy(authorEdit = AuthorEdit(1, s.author)))()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun goldenPolish() = rule.shot("settings-pl") { screen(s)() }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun polishSiteLine() {
        rule.setContent { WpisnikTheme { screen(s)() } }
        rule.onNodeWithText("git.example.org, klucz SSH, 2 foldery").assertIsDisplayed()
        rule.onNodeWithText("Polski").assertIsDisplayed()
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
        rule.setContent { WpisnikTheme { screen(s, calls)() } }
        rule.target("blog.example.org").assertTarget48().performClick()
        rule.target("Sign-in and key").assertTarget48().performClick()
        rule.target("blog.example.org").performClick()
        rule.target("Where posts go").performClick()
        assertEquals(listOf("signin", "folders"), calls)
    }
    @Test fun keyChangedDialogButtonsDoWhatTheySay() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { screen(s.copy(keyChanged = changed, keyChallenge = challenge), calls)() } }
        rule.target("The server's key changed").assertTarget48().performClick()
        rule.onNodeWithText("Now: SHA256:" + "B".repeat(43)).assertIsDisplayed()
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
        assertEquals(listOf("language:en", "language:null", "photo:1600"), calls)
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
        val rules = rule.onRoot().captureToImage().insetRules(colors!!.outlineVariant, density)
        assertEquals("one rule before each of the three labels: $rules", 3, rules.size)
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
        rule.setContent { WpisnikTheme { screen(s.copy(keyChanged = changed, keyChallenge = challenge))() } }
        val title = "Ustawienia"
        val layout = rule.onNodeWithText(title).textLayout()
        assertEquals(1, layout.lineCount); assertFalse(layout.isLineEllipsized(0)); assertEquals(title.length, layout.getLineEnd(0, visibleEnd = true))
        for (row in listOf("Język", "Rozmiar zdjęć")) {
            rule.target(row).performScrollTo().performClick()
            rule.assertInsidePanel(inDialog("Anuluj").performScrollTo().assertTarget48())
            inDialog("Anuluj").performClick(); rule.onNode(isDialog()).assertDoesNotExist()
        }
        rule.target("Klucz serwera się zmienił").performScrollTo().performClick()
        for (button in listOf("Anuluj", "Zaufaj nowemu kluczowi")) rule.assertInsidePanel(inDialog(button).performScrollTo().assertTarget48())
    }
    // The two fingerprints stand in one block on surfaceContainerHigh in the small monospace style (D.15).
    @Test fun keyChangedFingerprintsShareOneBlock() {
        setLight { screen(s.copy(keyChanged = changed, keyChallenge = challenge), keyDialogOpen = true)() }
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
        val sentence = rule.onNodeWithText("Trust the new key only if", substring = true).textLayout().layoutInput.style
        assertEquals(colors!!.onSurfaceVariant, sentence.color)
    }

    @Test fun languageRowHiddenWithoutLanguages() {
        rule.setContent { WpisnikTheme { screen(s.copy(languages = emptyList(), defaultLanguage = null))() } }
        rule.onNodeWithText("Language").assertDoesNotExist()
    }
}
