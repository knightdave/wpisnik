package pl.rycerz.wpisnik.ui.settings

import androidx.compose.runtime.Composable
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

    @Test fun languageRowHiddenWithoutLanguages() {
        rule.setContent { WpisnikTheme { screen(s.copy(languages = emptyList(), defaultLanguage = null))() } }
        rule.onNodeWithText("Language").assertDoesNotExist()
    }
}
