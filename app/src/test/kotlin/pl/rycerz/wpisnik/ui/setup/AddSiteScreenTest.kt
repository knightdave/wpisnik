package pl.rycerz.wpisnik.ui.setup

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsPropertiesAndroid
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.InspectableValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertLeftPositionInRootIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertFalse
import pl.rycerz.wpisnik.ui.parts.textLayout
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.data.ChildRequest
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.mapping
import pl.rycerz.wpisnik.data.SetupDownload
import pl.rycerz.wpisnik.data.SetupStage
import pl.rycerz.wpisnik.ui.LocalAccess
import pl.rycerz.wpisnik.ui.LocalAccessPrompt
import pl.rycerz.wpisnik.ui.captureWindows
import pl.rycerz.wpisnik.ui.assertDialogTitleWhole
import pl.rycerz.wpisnik.ui.assertNamedDialog
import pl.rycerz.wpisnik.ui.assertTarget48
import pl.rycerz.wpisnik.ui.assertTextsWhole
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.target
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme
import pl.rycerz.wpisnik.ui.windowShot

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "en-w360dp-h760dp-xhdpi")
class AddSiteScreenTest {
    @get:Rule val rule = createComposeRule()
    private val key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleKeyForScreenshotsOnly0000000000000 wpisnik"
    private val ssh = "git@git.example.org:ola/blog.git"
    private val https = "https://git.example.org/ola/blog.git"
    private val offer = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:Wpisnik0InventedHostKeyFingerprintForGolden")
    private val old = offer.copy(fingerprint = "SHA256:" + "A".repeat(43))
    private val trustNeeded = ConnectOutcome.TrustNeeded(HostKeyStore.Challenge(offer, HostKeyStore.Verdict.Unknown, 1))
    private val base = AddSiteState(ssh, RemoteAddress.parse(ssh), publicKey = key)
    private val intro = "Wpisnik publishes posts to a website that is kept in a git repository. Start with the repository's address."

    private fun changed(pinned: HostKeyOffer?) =
        ConnectOutcome.KeyChanged(HostKeyStore.Challenge(offer, HostKeyStore.Verdict.Changed(pinned), 2))

    @Composable
    private fun Screen(
        state: AddSiteState,
        calls: MutableList<String> = mutableListOf(),
        onSavedCopies: (() -> Unit)? = null,
        onCancelTrust: () -> Unit = { calls += "cancel" },
        onAddress: (String) -> Unit = {},
    ) {
        AddSiteScreen(
            state = state,
            onSavedCopies = onSavedCopies,
            onBack = if (state.repair) ({ calls += "back" }) else null,
            onAddress = onAddress,
            onConnect = { calls += "connect" },
            onApproveDownload = { calls += "continue" },
            onCancelDownload = { calls += "cancel" },
            onTrust = { calls += "trust:${it.offered.fingerprint}#${it.observation}" },
            onCancelTrust = onCancelTrust,
            onCopy = { calls += "copy:$it" },
            onShare = { calls += "share:$it" },
            onNewKey = { calls += "newkey" },
            onRetryKey = { calls += "retrykey" },
            onImportKey = { calls += "import" },
            onSignIn = { calls += "sign-in" },
            onOpenSettings = { calls += "settings" },
        )
    }

    @Composable
    private fun Import(prompt: KeyPrompt, repair: Boolean = false) {
        Screen(base.copy(keyPrompt = prompt, repair = repair))
        val scope = rememberCoroutineScope()
        val entry = remember { KeyImport(scope, Dispatchers.IO, {}, {}) }
        KeyImportDialog(prompt, entry, repair)
    }

    private fun downloading(bytes: Long? = null) = AddSiteState(
        https, RemoteAddress.parse(https), busy = SetupStage.CONNECTING,
        download = Download(SetupDownload({ _, _ -> }, {}), "main", bytes),
    )

    @Test fun localNetworkReason() {
        val access = LocalAccess { true }
        access.offer { error("not approved") }
        val url = "git@blog.local:ola/blog.git"
        rule.windowShot("addsite-local-network", hasText("Connect on the local network?")) {
            Screen(base.copy(address = url, parsed = RemoteAddress.parse(url)))
            LocalAccessPrompt(access)
        }
        inDialog("Continue").assertTarget48()
        inDialog("Cancel").assertTarget48().performClick()
        rule.waitForIdle()
        assertTrue(access.step == null)
    }

    @Test @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun localNetworkDenied() {
        RuntimeEnvironment.setFontScale(2f)
        val access = LocalAccess { true }
        access.offer { error("not approved") }
        assertTrue(access.launch())
        access.returned()
        val url = "git@blog.local:ola/blog.git"
        rule.windowShot("addsite-local-network-pl-large", hasText("Sieć lokalna"), dark = true) {
            Screen(base.copy(address = url, parsed = RemoteAddress.parse(url), repair = true))
            LocalAccessPrompt(access)
        }
        inDialog("Ustawienia aplikacji").assertTarget48().assertIsDisplayed()
    }

    @Test fun fullDownloadChoice() {
        val calls = mutableListOf<String>()
        val pending = downloading()
        rule.windowShot("addsite-full-download", hasText("Download all files?")) { Screen(pending, calls) }
        inDialog("Continue").assertTarget48()
        inDialog("Cancel").assertTarget48().performClick()
        assertEquals(listOf("cancel"), calls)
    }

    @Test
    @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun fullDownloadProgress() {
        RuntimeEnvironment.setFontScale(2f)
        val active = downloading(18_400_000)
        val calls = mutableListOf<String>()
        rule.windowShot("addsite-full-download-pl-large", hasText("Pobieranie plików"), dark = true) { Screen(active, calls) }
        rule.onNode(isDialog()).performTouchInput { click(Offset(10f, center.y)) }
        inDialog("Anuluj").performScrollTo().assertTarget48().assertIsDisplayed().performClick()
        assertEquals(listOf("cancel"), calls)
    }

    @Test fun importChoice() = rule.windowShot("addsite-key-source", hasText("Use my own key")) {
        Import(KeyPrompt.Source)
    }

    @Test fun importBadPassphrase() = rule.windowShot("addsite-key-passphrase-dark", hasText("Unlock this key"), dark = true) {
        Import(KeyPrompt.Unlock(true))
    }

    @Test
    @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun importConfirm() {
        RuntimeEnvironment.setFontScale(2f)
        rule.windowShot("addsite-key-confirm-pl-large", hasText("Użyć tego klucza?")) {
            Import(KeyPrompt.Confirm("SHA256:" + "A".repeat(43)), repair = true)
        }
        inDialog("Użyj klucza").performScrollTo().assertIsDisplayed()
    }

    @Test fun empty() = rule.shot("addsite-empty") { Screen(AddSiteState()) }
    @Test fun emptyDark() = rule.shot("addsite-empty-dark", dark = true) { Screen(AddSiteState()) }

    @Test
    @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun emptyPolishLarge() {
        RuntimeEnvironment.setFontScale(2f)
        rule.shot("addsite-empty-pl-large") { Screen(AddSiteState()) }
    }
    @Test fun sshKeyCard() = rule.shot("addsite-ssh") { Screen(base) }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun emptyPolish() {
        rule.shot("addsite-empty-pl") { Screen(AddSiteState()) }
        rule.onNodeWithText("Dodaj swoją stronę").assertIsDisplayed()
        rule.assertTextsWhole()
    }

    @Test @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun sshKeyCardPolish() {
        rule.shot("addsite-ssh-pl") { Screen(base) }
        for (label in listOf("Kopiuj", "Udostępnij", "Połącz", "Więcej opcji")) rule.target(label).assertTarget48()
        rule.assertTextsWhole()
    }
    @Test fun sshKeyCardDark() = rule.shot("addsite-ssh-dark", dark = true) { Screen(base) }
    // At 3 s the spinner is drawn as a ring, not as the first frame of its animation.
    @Test fun reading() = rule.shot("addsite-reading", atMillis = 3000) { Screen(base.copy(busy = SetupStage.READING)) }
    @Test fun noConnection() = rule.shot("addsite-no-connection") { Screen(base.copy(outcome = ConnectOutcome.NoConnection)) }
    @Test fun movedToAnotherRepository() {
        val address = "git@git.example.net:ola/blog.git"
        var state by mutableStateOf(base.copy(address = address, parsed = RemoteAddress.parse(address), repair = true,
            savedAddress = ssh, outcome = ConnectOutcome.OtherRepository))
        val typed = mutableListOf<String>()
        rule.shot("addsite-moved") { Screen(state, onAddress = { typed += it }) }
        rule.onNodeWithTag("address-field").performTextReplacement("git@git.example.net:\nola/blog.git")
        assertEquals(listOf(address), typed)
        rule.runOnIdle { state = state.copy(addressLocked = true) }
        rule.onNodeWithTag("address-field").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.SetText))
    }
    @Test fun keyChanged() = rule.shot("addsite-key-changed") { Screen(base.copy(outcome = changed(old))) }
    @Test fun repairKeyChanged() = rule.shot("addsite-repair-key-changed") { Screen(base.copy(repair = true, outcome = changed(old))) }
    @Test fun keyUnreadable() = rule.shot("addsite-key-unreadable") { Screen(base.copy(publicKey = null, keyUnreadable = true)) }
    private fun signIn(repair: Boolean) = AddSiteState(https, RemoteAddress.parse(https), repair = repair).also {
        val fields = checkNotNull(it.signIn)
        fields.user.setTextAndPlaceCursorAtEnd("ola")
        fields.password.setTextAndPlaceCursorAtEnd("sample")
    }

    @Test fun httpsSignIn() {
        val state = signIn(false)
        rule.shot("addsite-https") { Screen(state) }
        rule.target("Connect").assertIsEnabled()
        rule.target("Show password for 5 seconds").assertTarget48()
        rule.target("Show password for 5 seconds").performClick()
        rule.target("Hide password").assertIsDisplayed()
        rule.mainClock.advanceTimeBy(5_100)
        rule.target("Show password for 5 seconds").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "pl-w320dp-h760dp-xhdpi")
    fun httpsRepairInLargePolish() {
        RuntimeEnvironment.setFontScale(2f)
        val state = signIn(true).copy(outcome = ConnectOutcome.SignInRefused)
        rule.shot("addsite-https-repair-pl", dark = true) { Screen(state) }
        rule.target("Pokaż hasło na 5 sekund").assertTarget48()
        rule.onNodeWithText("Serwer odrzucił tę nazwę użytkownika lub hasło.").performScrollTo().assertIsDisplayed()
        rule.target("Połącz").assertIsEnabled()
    }
    @Test fun trustDialog() = rule.windowShot("addsite-trust", hasText("Trust this server?")) { Screen(base.copy(outcome = trustNeeded)) }

    /** First launch, top to bottom: the 64 dp mark at the start edge, the intro sentence, the field, the hint. */
    @Test fun firstLaunchOrder() {
        rule.setContent { WpisnikTheme(dark = false, dynamicColor = false) { Screen(AddSiteState()) } }
        val mark = rule.onNodeWithTag("setup-mark", useUnmergedTree = true)
            .assertWidthIsEqualTo(64.dp).assertHeightIsEqualTo(64.dp).assertLeftPositionInRootIsEqualTo(16.dp)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
        // The mark is decoration: neither it nor anything under it has a name.
        rule.onAllNodes(hasAnyAncestor(hasTestTag("setup-mark")) and SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription), useUnmergedTree = true)
            .assertCountEquals(0)
        rule.onAllNodes(hasContentDescription("Mark", substring = true, ignoreCase = true), useUnmergedTree = true).assertCountEquals(0)
        val intro = rule.onNodeWithText(intro).assertIsDisplayed().assertLeftPositionInRootIsEqualTo(16.dp)
        assertEquals(16f, intro.textLayout().layoutInput.style.fontSize.value, 0f)   // bodyLarge
        val field = rule.onNodeWithTag("address-field")
        // The field merges its label and hint; their own nodes are in the unmerged tree.
        val hint = rule.onNodeWithText("Paste the address you use with git clone", useUnmergedTree = true).assertIsDisplayed()
        val label = rule.onNodeWithText("Repository address", useUnmergedTree = true)
        val m = mark.fetchSemanticsNode().boundsInRoot
        val i = intro.fetchSemanticsNode().boundsInRoot
        val f = field.fetchSemanticsNode().boundsInRoot
        val h = hint.fetchSemanticsNode().boundsInRoot
        val l = label.fetchSemanticsNode().boundsInRoot
        val density = field.fetchSemanticsNode().layoutInfo.density
        assertTrue("the mark stands above the sentence: $m, $i", m.bottom <= i.top)
        assertEquals("the sentence stands 12 dp above the field", with(density) { 12.dp.toPx() }, f.top - i.bottom, 1f)
        // The hint stands under the field's editable text, measured where that text is laid out, and under the label.
        val text = editableTextBounds(field)
        assertEquals("the editable text is one line high", field.textLayout().size.height.toFloat(), text.height, 1f)
        assertTrue("the editable text $text lies inside the field $f", text.top >= f.top && text.bottom <= f.bottom)
        assertTrue("the hint $h is under the editable text $text", h.top >= text.bottom)
        assertTrue("the hint $h is under the label $l", h.top >= l.bottom)
        assertTrue("the hint $h is inside the field's node $f", h.bottom <= f.bottom + 0.5f)
        rule.onNodeWithText("Wpisnik publishes posts", substring = true).assertIsDisplayed()
    }

    /**
     * The root bounds of the field's editable text: the decoration box's part with the layout id "TextField", which
     * holds the text and the caret. The field is one semantics node, so this walks its layout children. Compose keeps
     * them behind an internal accessor (LayoutNode.getChildrenInfo), reached by reflection; if that name changes, this
     * fails loudly.
     */
    private fun editableTextBounds(field: SemanticsNodeInteraction): Rect {
        fun children(info: LayoutInfo): List<LayoutInfo> =
            (info.javaClass.getMethod("getChildrenInfo").invoke(info) as List<*>).map { it as LayoutInfo }
        fun isText(info: LayoutInfo) = info.getModifierInfo().any {
            (it.modifier as? InspectableValue)?.let { v -> v.nameFallback == "layoutId" && v.valueOverride == "TextField" } == true
        }
        fun find(info: LayoutInfo): LayoutInfo? = if (isText(info)) info else children(info).firstNotNullOfOrNull(::find)
        val text = find(field.fetchSemanticsNode().layoutInfo) ?: throw AssertionError("no editable text in the field")
        return text.coordinates.boundsInRoot()
    }

    /** The intro and the mark leave once anything is typed or any outcome shows; the hint stays while nothing parses. */
    @Test fun introLeavesOnceTyped() {
        var state by mutableStateOf(AddSiteState())
        rule.setContent { WpisnikTheme { Screen(state, onAddress = { state = AddSiteState(it, RemoteAddress.parse(it)) }) } }
        val hint = "Paste the address you use with git clone"
        rule.onNodeWithText(intro).assertIsDisplayed()
        rule.onNodeWithTag("setup-mark", useUnmergedTree = true).assertExists()
        rule.onNodeWithText(hint).assertIsDisplayed()
        rule.onNodeWithTag("address-field").performTextInput("g")
        rule.onNodeWithText(intro).assertDoesNotExist()
        rule.onNodeWithTag("setup-mark", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText(hint).assertIsDisplayed()                          // still nothing that parses
        rule.onNodeWithTag("address-field").performTextClearance()
        rule.onNodeWithText(intro).assertIsDisplayed()
        rule.onNodeWithTag("setup-mark", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("address-field").performTextInput(ssh)
        rule.onNodeWithText(intro).assertDoesNotExist()
        rule.onNodeWithText(hint).assertDoesNotExist()
        rule.runOnIdle { state = AddSiteState(outcome = ConnectOutcome.NoConnection) }
        rule.onNodeWithTag("outcome").assertIsDisplayed()
        rule.onNodeWithText(intro).assertDoesNotExist()
        rule.onNodeWithTag("setup-mark", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText(hint, useUnmergedTree = true).assertIsDisplayed()  // empty, so still the hint
    }

    /** At twice the font size in Polish both titles of the screen stay whole on one line. */
    @Test
    @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun titlesAreWholeAtLargePolishText() {
        RuntimeEnvironment.setFontScale(2f)
        var state by mutableStateOf(AddSiteState())
        rule.setContent { WpisnikTheme { Screen(state) } }
        for (title in listOf("Dodaj swoją stronę", "Adres i logowanie")) {
            if (title == "Adres i logowanie") rule.runOnIdle { state = base.copy(repair = true) }
            val layout = rule.onNodeWithText(title).textLayout()
            assertEquals(title, 1, layout.lineCount)
            assertFalse(title, layout.isLineEllipsized(0))
            assertFalse(title, layout.hasVisualOverflow)
            assertEquals(title, title.length, layout.getLineEnd(0, visibleEnd = true))
        }
        rule.target("Wstecz").assertTarget48()
    }

    @Test fun repairShowsTheEntireRepositoryAddress() {
        val address = "git@git.example.org:publications/field-notes/woodland-journal.git"
        val state = base.copy(address = address, parsed = RemoteAddress.parse(address), repair = true)
        rule.shot("addsite-repair-long-address") { Screen(state) }
        val layouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithTag("address-field").performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            it(layouts)
        }
        val layout = layouts.single { it.layoutInput.text.text == address }
        val lastLine = layout.getLineForOffset(address.lastIndex)
        assertTrue(lastLine > 0)
        assertEquals(address.length, layout.getLineEnd(lastLine, visibleEnd = true))
        assertTrue(!layout.hasVisualOverflow)
    }

    @Test fun connectIsDisabledWithoutAccessAndWhileBusy() {
        var state by mutableStateOf(AddSiteState())
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(state, calls, onSavedCopies = { calls += "copies" }) } }
        rule.target("Saved copies").assertIsEnabled().assertTarget48()
        rule.target("Connect").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Back").assertDoesNotExist()
        rule.runOnIdle { state = AddSiteState("invalid") }
        rule.onNodeWithText("Paste the address you use with git clone").assertIsDisplayed()
        rule.runOnIdle { state = AddSiteState(https, RemoteAddress.parse(https)) }
        rule.target("Connect").assertIsNotEnabled()
        rule.onNodeWithTag("public-key").assertDoesNotExist()
        val fields = checkNotNull(state.signIn)
        rule.runOnIdle {
            fields.user.setTextAndPlaceCursorAtEnd("ola:one")
            fields.password.setTextAndPlaceCursorAtEnd("sample\t")
        }
        rule.target("Connect").assertIsNotEnabled()
        rule.onNodeWithText("Use a name without colons or control characters.").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Remove line breaks, tabs or other control characters.").performScrollTo().assertIsDisplayed()
        rule.runOnIdle {
            fields.user.setTextAndPlaceCursorAtEnd("ola")
            fields.password.setTextAndPlaceCursorAtEnd("sample")
        }
        rule.target("Connect").assertIsEnabled()
        rule.runOnIdle { state = base }
        rule.target("Connect").assertIsEnabled()
        val keyTop = rule.onNodeWithTag("public-key").fetchSemanticsNode().boundsInRoot.top
        rule.runOnIdle { state = base.copy(busy = SetupStage.CONNECTING, download = Download(SetupDownload({ _, _ -> }, {}))) }
        rule.target("Connecting to git.example.org...").assertIsNotEnabled()
        rule.target("Saved copies").assertIsNotEnabled()
        rule.target("Cancel").assertTarget48().assertIsDisplayed().performClick()
        assertEquals(listOf("cancel"), calls)
        assertEquals(keyTop, rule.onNodeWithTag("public-key").fetchSemanticsNode().boundsInRoot.top, 1f)
    }

    @Test fun keyCardControlsAreNamedLargeEnoughAndShareOnlyThePublicLine() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(base, calls) } }
        rule.onNodeWithText("This phone's public key").assertIsDisplayed()
        rule.onNodeWithTag("public-key").assertIsDisplayed()
        rule.target("Copy").assertTarget48().performClick()
        rule.target("Share").assertTarget48().performClick()
        assertEquals(listOf("copy:$key", "share:$key"), calls)
        rule.target("Connect").assertTarget48()
        rule.target("More options").assertTarget48().performClick()
        rule.onNode(hasText("Use my own key") and hasClickAction()).assertIsEnabled().assertTarget48().performClick()
        assertEquals("import", calls.last())
    }

    private fun inDialog(label: String) = rule.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun trustDialogButtonsDoWhatTheySay() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(base.copy(outcome = trustNeeded), calls) } }
        rule.onNodeWithText(offer.fingerprint).assertIsDisplayed()
        rule.assertNamedDialog("Trust this server?")
        rule.assertDialogTitleWhole("Trust this server?")
        rule.onNodeWithTag("dialog-scroll-cue", useUnmergedTree = true).assertDoesNotExist()
        val exportsTags = SemanticsMatcher.expectValue(SemanticsPropertiesAndroid.TestTagsAsResourceId, true)
        rule.onNode(hasTestTag("fingerprint") and hasText("SHA256:", substring = true) and hasAnyAncestor(exportsTags), useUnmergedTree = true).assertExists()
        inDialog("Copy").assertTarget48().performClick()
        inDialog("Trust").assertTarget48().performClick()
        assertEquals(listOf("copy:${offer.fingerprint}", "trust:${offer.fingerprint}#1"), calls)
    }

    @Test fun trustDialogCancelCallsOnlyCancel() {
        val calls = mutableListOf<String>()
        var state by mutableStateOf(base.copy(outcome = trustNeeded))
        rule.setContent {
            WpisnikTheme {
                Screen(state, calls, onCancelTrust = {
                    calls += "cancel"
                    state = base
                })
            }
        }
        inDialog("Cancel").assertTarget48().performClick()
        rule.onNodeWithText("Trust this server?").assertDoesNotExist()
        assertEquals(listOf("cancel"), calls)
    }

    @Test fun everyFailureSaysWhatHappened() {
        var state by mutableStateOf(base)
        rule.setContent { WpisnikTheme { Screen(state) } }
        fun says(sentence: String, next: AddSiteState) {
            rule.runOnIdle { state = next }
            rule.onNode(hasTestTag("outcome") and hasText(sentence)).assertIsDisplayed()
        }
        for ((outcome, sentence) in listOf(
            ConnectOutcome.KeyNotOnServer to "The server does not know this key yet. Add it there, then connect again.",
            ConnectOutcome.ReadOnly to "This key can read the site but not publish to it.",
            ConnectOutcome.NoConnection to "Could not reach git.example.org. Check the address and your connection.",
            ConnectOutcome.NotFound to "There is no repository at this address.",
            ConnectOutcome.MissingBranch to "This address does not have the branch your site uses.",
            ConnectOutcome.Failed to "Something went wrong. Try again.",
        )) says(sentence, base.copy(outcome = outcome))
        says("You can read the site. To publish, use an account or access token with permission to write.",
            signIn(false).copy(outcome = ConnectOutcome.ReadOnly))
    }

    @Test fun redirectedNamesAtMostTheHost() {
        var state by mutableStateOf(base.copy(outcome = ConnectOutcome.Redirected("other.example.org")))
        rule.setContent { WpisnikTheme { Screen(state) } }
        rule.onNode(hasTestTag("outcome") and hasText("The server sent Wpisnik to another address (other.example.org).", substring = true))
            .assertIsDisplayed()
        rule.runOnIdle { state = base.copy(outcome = ConnectOutcome.Redirected(null)) }
        rule.onNodeWithText("The server sent Wpisnik to another address. Wpisnik only connects", substring = true).assertIsDisplayed()
    }

    @Test fun repairModeOffersSettingsNotTrustAndHasBack() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(base.copy(repair = true, outcome = changed(null)), calls) } }
        rule.onNodeWithText("Before: could not be read").assertIsDisplayed()
        rule.onNodeWithText("Trust the new key").assertDoesNotExist()
        rule.target("Settings").assertTarget48().performClick()
        rule.target("Back").assertTarget48().performClick()
        assertEquals(listOf("settings", "back"), calls)
    }

    @Test fun unreadableKeyOffersReplacementInsteadOfExposingCopyOrShare() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(base.copy(publicKey = null, keyUnreadable = true), calls) } }
        rule.onNodeWithTag("public-key").assertDoesNotExist()
        rule.target("Connect").assertIsNotEnabled()
        rule.target("Copy").assertDoesNotExist()
        rule.target("Share").assertDoesNotExist()
        rule.target("Make a new key").assertTarget48().performClick()
        assertEquals(listOf("newkey"), calls)
    }

    @Test fun failedKeyCreationOffersRetryWithConnectDisabled() {
        val calls = mutableListOf<String>()
        rule.setContent {
            WpisnikTheme { Screen(base.copy(repair = true, publicKey = null, outcome = ConnectOutcome.Failed), calls) }
        }
        rule.target("Connect").assertIsNotEnabled()
        rule.target("Make a new key").assertDoesNotExist()
        rule.target("Try again").assertTarget48().performClick()
        assertEquals(listOf("retrykey"), calls)
    }

    @Test fun reconnectShowsTheFoldersOwnKeyEvenWhenTheSiteTrustsItsReplacement() {
        val store = SiteStore(RuntimeEnvironment.getApplication().cacheDir.resolve("site"), {})
        val site = selectedFolder(store)
        val module = store.mapping(site, "writing")
        val remote = module.destination()
        val saved = ChildRepository(module.path, module.url, module.branch, remote.url, "main", "main",
            module.pin, module.pin, "saved", "access", old.fingerprint)
        val request = ChildRequest(site.copy(children = listOf(saved)), module, remote, false, useSavedAccess = true)
        val key = ConnectOutcome.FolderKey(request, HostKeyStore.Challenge(offer, HostKeyStore.Verdict.Trusted, 3))
        val current = base.copy(address = remote.url, parsed = remote, folder = module.path, reuseAccess = true, outcome = key)
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(current, calls) } }
        rule.assertNamedDialog("Folder server key")
        rule.onNodeWithText(old.fingerprint).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(offer.fingerprint).performScrollTo().assertIsDisplayed()
        rule.target("Reconnect").performScrollTo().assertTarget48().performClick()
        assertEquals(listOf("trust:${offer.fingerprint}#3"), calls)
    }

    @Test fun firstSetupTrustsExactlyTheChangedKeyItDisplays() {
        val calls = mutableListOf<String>()
        rule.setContent { WpisnikTheme { Screen(base.copy(outcome = changed(old)), calls) } }
        rule.onNodeWithText("Before: ${old.fingerprint}").assertIsDisplayed()
        rule.onNodeWithText("Now: ${offer.fingerprint}").assertIsDisplayed()
        rule.target("Trust the new key").assertTarget48().performClick()
        assertEquals(listOf("trust:${offer.fingerprint}#2"), calls)
    }

    @Test fun fittingDialogHasNoScrollCueOnItsFirstFrame() {
        rule.mainClock.autoAdvance = false
        rule.setContent { WpisnikTheme { TrustDialog(trustNeeded.challenge, {}, {}, {}) } }
        rule.onNodeWithText(offer.fingerprint).assertExists()
        val cue = rule.onNodeWithTag("dialog-scroll-cue", useUnmergedTree = true)
        cue.assertDoesNotExist()
        rule.mainClock.advanceTimeByFrame()
        cue.assertDoesNotExist()
    }

    @Test fun gutterTapsCancelOnceAndThePanelConsumesTouches() {
        var cancels = 0
        rule.setContent {
            WpisnikTheme { TrustDialog(trustNeeded.challenge, {}, { cancels++ }, { error("unexpected trust") }) }
        }
        val dialog = rule.onNode(isDialog())
        rule.onNodeWithTag("fingerprint").performTouchInput { click(center) }
        rule.runOnIdle { assertEquals(0, cancels) }
        dialog.performTouchInput { click(Offset(10f, center.y)) }
        rule.runOnIdle { assertEquals(1, cancels) }
        dialog.performTouchInput { click(Offset(width - 10f, center.y)) }
        rule.runOnIdle { assertEquals(2, cancels) }
    }

    @Test
    @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun dialogShowsScrollCueOnlyWhileContentRemainsBelow() {
        RuntimeEnvironment.setFontScale(2f)
        rule.windowShot("addsite-trust-pl-large", hasText("Zaufać temu serwerowi?")) {
            Screen(base.copy(outcome = trustNeeded))
        }
        rule.assertDialogTitleWhole("Zaufać temu serwerowi?")
        val cue = rule.onNodeWithTag("dialog-scroll-cue", useUnmergedTree = true)
        cue.assertIsDisplayed()
        inDialog("Zaufaj").performScrollTo().assertIsDisplayed()
        cue.assertIsDisplayed()
        // The faded decision labels occupy less than one percent of this capture.
        rule.captureWindows("addsite-trust-pl-large-decisions", changeThreshold = 0.001f)
        rule.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 10_000f) }
        rule.waitForIdle()
        cue.assertDoesNotExist()
        inDialog("Zaufaj").assertIsDisplayed()
        rule.captureWindows("addsite-trust-pl-large-end")
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h760dp-xhdpi")
    fun wrappedKeyActionsHaveVerticalSpacing() {
        RuntimeEnvironment.setFontScale(2f)
        rule.setContent { WpisnikTheme { Screen(base.copy(repair = true)) } }
        val share = rule.target("Udostępnij").performScrollTo().fetchSemanticsNode()
        val copy = rule.target("Kopiuj").fetchSemanticsNode()
        val gap = share.positionInRoot.y - copy.positionInRoot.y - copy.size.height
        assertTrue("wrapped actions have an 8dp gap", gap >= with(copy.layoutInfo.density) { 8.dp.roundToPx() } - 1)
    }

    @Test
    @Config(qualifiers = "pl-w320dp-h560dp-xhdpi")
    fun largePolishDialogKeepsWrappedDecisionsAtTheTrailingEdge() {
        RuntimeEnvironment.setFontScale(2f)
        val calls = mutableListOf<String>()
        rule.setContent {
            WpisnikTheme {
                TrustDialog(trustNeeded.challenge, { calls += it }, { calls += "cancel" }, { calls += "trust" })
            }
        }
        val copy = rule.target("Kopiuj")
        val cancel = rule.target("Anuluj")
        val trust = rule.target("Zaufaj")
        for (action in listOf(copy, cancel, trust)) action.performScrollTo().assertTarget48().performClick()
        rule.runOnIdle { assertEquals(listOf(offer.fingerprint, "cancel", "trust"), calls) }
        val copyBounds = copy.fetchSemanticsNode().boundsInRoot
        val cancelBounds = cancel.fetchSemanticsNode().boundsInRoot
        val trustBounds = trust.fetchSemanticsNode().boundsInRoot
        val dialog = rule.onNode(isDialog()).fetchSemanticsNode()
        val contentRight = dialog.boundsInRoot.right - with(dialog.layoutInfo.density) { 44.dp.toPx() }
        assertTrue("decision group must wrap below Copy: $copyBounds, $cancelBounds, $trustBounds", cancelBounds.top >= copyBounds.bottom - 1f)
        assertTrue("Cancel must come before Trust", cancelBounds.right <= trustBounds.left + 1f || cancelBounds.bottom <= trustBounds.top + 1f)
        assertEquals("Trust aligns to end of the content", contentRight, trustBounds.right, 1f)
    }

    @Test
    @Config(qualifiers = "en-w320dp-h360dp-xhdpi")
    fun formScrollsAtLargeTextSizeAndKeepsConnectReachable() {
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.8f)) {
                WpisnikTheme { Screen(base.copy(outcome = changed(old))) }
            }
        }
        rule.target("Connect").assertTarget48().assertIsDisplayed()
        rule.target("Share").performScrollTo().assertTarget48().assertIsDisplayed()
    }
}
