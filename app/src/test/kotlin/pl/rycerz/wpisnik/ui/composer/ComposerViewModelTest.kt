package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.placeCursorAtEnd
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.RecordingScheduler
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.Publishers
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PictureSpot
import pl.rycerz.wpisnik.core.post.PostPictures
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile.Problem
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.SettingsStorageQueue
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.repoDir
import pl.rycerz.wpisnik.ui.setup.selectedFolder
import pl.rycerz.wpisnik.photos.ImportedPhoto
import pl.rycerz.wpisnik.outbox.Outbox
import pl.rycerz.wpisnik.outbox.OutboxActions
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.outbox.SendOutcome
import pl.rycerz.wpisnik.photos.PhotoBatch
import pl.rycerz.wpisnik.photos.PhotoFailure
import pl.rycerz.wpisnik.workedExample
import java.io.File
import java.time.OffsetDateTime
import java.util.IdentityHashMap
import kotlin.coroutines.CoroutineContext

/**
 * A main dispatcher that can keep the one dispatch after [holdNext] until [release]; delays stay on the test scheduler.
 * Holding the main side of a returning outbox call keeps its answer from the session while the call itself is done.
 */
@OptIn(InternalCoroutinesApi::class)
private class HoldingMain(private val inner: TestDispatcher) : CoroutineDispatcher(), Delay by inner {
    private val held = ArrayDeque<Pair<CoroutineContext, Runnable>>()
    private var armed = false

    fun holdNext() {
        armed = true
    }

    fun release() {
        while (held.isNotEmpty()) held.removeFirst().let { (context, block) -> inner.dispatch(context, block) }
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (armed) {
            armed = false
            held.addLast(context to block)
        } else inner.dispatch(context, block)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ComposerViewModelTest {
    @get:Rule val tmp = TemporaryFolder()

    private val post = "src/content/post"
    private val pleroma = "src/content/pleroma"
    private val rain = "Rain over the old bridge. The square was empty."
    private val ola = Identity("Ola Nowak", "ola@example.org")
    private val address = "git@git.example.org:ola/blog.git"
    private val withDraftRule = workedExample.copy(folders = workedExample.folders.map {
        if (it.path == post) it.copy(draft = DraftRule("draft", "true", "false")) else it
    })

    private fun site(profile: SiteProfile = workedExample, author: Identity? = ola) =
        Site(address, null, profile, author, resolvedBranch = "main")

    private fun folderChanged(change: (pl.rycerz.wpisnik.core.site.Folder) -> pl.rycerz.wpisnik.core.site.Folder) =
        workedExample.copy(folders = workedExample.folders.map { if (it.path == post) change(it) else it })

    private val stores = mutableListOf<ViewModelStore>()
    private val gates = IdentityHashMap<TextFieldState, InputTransformation>()
    private var siteCalls = 0
    private val onIo = mutableListOf<Pair<String, Boolean>>()   // the view model's other blocking calls
    private val authors = mutableListOf<Identity>()   // the authors written, in the order the queue wrote them
    private var authorAnswer = true
    // The application's settings queue, which the route hands the author to; its worker can be held.
    private lateinit var settingsIo: TestIo
    private lateinit var settings: SettingsStorageQueue
    // When set, the queue also stores each author there, as the route's write does.
    private var disk: SiteStore? = null
    private var cures = 0
    private var usedReads = 0

    @Before fun setMain() = Dispatchers.setMain(StandardTestDispatcher())

    @After fun resetMain() {
        stores.forEach { it.clear() }
        Dispatchers.resetMain()
    }

    /**
     * [runTest] that clears every composer it made before the test ends, as leaving the screen would. A composer's
     * ticker runs until its view model is cleared, and runTest runs every remaining task once the body has returned.
     */
    private fun composerTest(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            stores.forEach { it.clear() }
        }
    }

    private fun TestScope.vm(
        outbox: ComposerOutbox,
        id: String? = null,
        io: TestIo = TestIo(StandardTestDispatcher(testScheduler)),
        site: Site? = site(),
        defaultLanguage: String? = "en",
        store: ViewModelStore = ViewModelStore(),
        usedTags: List<String> = emptyList(),
        conflict: String? = null,
        clock: () -> java.time.Instant = java.time.Instant::now,
        restoredTime: OffsetDateTime? = null,
        startFormatted: Boolean = false,
        photoLimit: Int = 10,
        readSite: () -> Site? = { site },
    ): ComposerViewModel {
        stores += store
        if (!::settings.isInitialized) {
            settingsIo = TestIo(StandardTestDispatcher(testScheduler))
            settings = SettingsStorageQueue(settingsIo)
        }
        val factory = viewModelFactory {
            initializer {
                ComposerViewModel(
                    outbox,
                    site = {
                        siteCalls++
                        onIo += "site" to TestIo.active
                        readSite()
                    },
                    saveAuthor = { author ->
                        onIo += "author" to TestIo.active
                        settings.submit {
                            authors += author
                            authorAnswer && disk?.update { stored -> stored.copy(author = author) } != false
                        }
                    },
                    cure = {
                        onIo += "cure" to TestIo.active
                        cures++
                    },
                    usedTags = {
                        usedReads++
                        usedTags
                    },
                    defaultLanguage = defaultLanguage,
                    id = id,
                    io = io,
                    photoConflict = conflict,
                    clock = clock,
                    restoredTime = restoredTime,
                    startFormatted = startFormatted,
                    photoLimit = photoLimit,
                )
            }
        }
        return ViewModelProvider(store, factory)[ComposerViewModel::class.java].also { m ->
            for (field in listOf(m.text, m.title, m.description)) gates[field] = m.gate
            runCurrent()
        }
    }

    /**
     * User input into [field] as a text field with the view model's gate delivers it: the edit, then the gate's
     * transformation on the same buffer, before anything is committed. No snapshot notification follows.
     */
    private fun input(field: TextFieldState, value: String) = field.edit {
        replace(0, length, value)
        with(gates.getValue(field)) { transformInput() }
    }

    /** [input], then the snapshot system's notification, as the screen would see it. */
    private fun TestScope.type(field: TextFieldState, value: String) {
        input(field, value)
        Snapshot.sendApplyNotifications()
        runCurrent()
    }

    /** [type] with the cursor placed at the end in the same edit, as typing the last character leaves it. */
    private fun TestScope.typeAtEnd(field: TextFieldState, value: String) {
        field.edit {
            replace(0, length, value)
            placeCursorAtEnd()
            with(gates.getValue(field)) { transformInput() }
        }
        Snapshot.sendApplyNotifications()
        runCurrent()
    }

    /** Lets the live check of the newest revision finish. */
    private fun TestScope.checked() {
        advanceTimeBy(CHECK_DELAY_MS)
        runCurrent()
    }

    private val ComposerViewModel.now get() = state.value

    private val shore = DraftPhoto("a".repeat(64), "webp")
    private val bay = DraftPhoto("b".repeat(64), "gif")

    @Test fun aMissingAttachmentCanBeRemovedWithoutLosingTextOrSavingAnotherMissingReference() = composerTest {
        val fake = FakeOutbox()
        val original = PostDraft("Our walk", post, language = "en", photos = listOf(shore, bay))
        fake.drafts["saved"] = original
        val store = object : ComposerOutbox by fake {
            override fun missing(photos: List<DraftPhoto>) = setOf(bay.sha256)
        }
        val m = vm(store, "saved")
        checked()
        assertEquals(1, m.now.missingPhoto)
        assertFalse(m.now.canSend)
        m.preparePicker()
        m.importPhotos { error("Adding photos must wait until the broken reference is removed") }
        type(m.text, rain)
        m.onBackground()
        runCurrent()
        assertEquals(rain, fake.drafts.getValue("saved").text)
        assertNull(m.now.picker)
        m.removePhoto(1)
        m.undoRemoval()
        checked()
        assertNull(m.now.missingPhoto)
        assertNull(m.now.removalId)
        assertEquals(listOf(shore), fake.drafts.getValue("saved").photos)
        assertTrue(m.now.canSend)
    }

    @Test fun aMissingInlinePhotoNeedsTheWriterToRemoveTheImageLineFirst() = composerTest {
        val fake = FakeOutbox()
        val original = PostDraft("Our walk", post, language = "en", photos = listOf(shore))
        val placed = pl.rycerz.wpisnik.core.post.PostPhotos.place(
            workedExample.copy(media = MediaRule("public/media", "/media", "sha256-sharded")),
            original, listOf(0), PictureSpot.Cursor(original.text.length),
        ).draft
        fake.drafts["saved"] = placed
        val store = object : ComposerOutbox by fake {
            override fun missing(photos: List<DraftPhoto>) = setOf(shore.sha256)
        }
        val m = vm(store, "saved")
        checked()
        assertTrue(m.now.missingInText)
        m.removePhoto(0)
        assertEquals(placed.photos, m.now.photos)
        assertEquals(placed.text, m.text.text.toString())
        type(m.text, original.text)
        checked()
        assertFalse(m.now.missingInText)
        m.removePhoto(0)
        checked()
        assertEquals(original.copy(photos = emptyList()), fake.drafts.getValue("saved"))
        assertTrue(m.now.canSend)
    }

    @Test fun aPhotoOnlyDraftSurvivesClosingAndAnEditAndCanBeSent() = composerTest {
        val fake = FakeOutbox()
        val noFields = site(folderChanged { it.copy(template = emptyList()) })
        val first = vm(fake, site = noFields)
        first.importPhotos { PhotoBatch(listOf(shore, bay)) }
        checked()
        assertTrue(first.now.canSend)
        first.describePhoto(1, "The bay")
        first.removePhoto(0)
        assertEquals(listOf(bay.copy(description = "The bay")), first.now.photos)
        first.undoRemoval()
        runCurrent()
        first.close()
        runCurrent()
        val id = fake.drafts.keys.single()
        val expected = listOf(shore, bay.copy(description = "The bay"))
        assertEquals(expected, fake.drafts.getValue(id).photos)
        val second = vm(fake, id, site = noFields)
        assertEquals(expected, second.now.photos)
        assertTrue(second.now.canSend)
        second.send()
        runCurrent()
        assertEquals(expected, fake.sends.single().draft?.photos)
    }

    @Test fun aPhotoAloneStillShowsTheSitesRequiredFields() = composerTest {
        val fake = FakeOutbox()
        val m = vm(fake)
        m.importPhotos { PhotoBatch(listOf(shore)) }
        checked()
        assertTrue(m.now.fieldsOpen)
        assertEquals(FieldError.Required, m.now.errors[ComposerField.Title])
        assertEquals(FieldError.Required, m.now.errors[ComposerField.Description])
        assertFalse(m.now.canSend)
        type(m.title, "Evening")
        type(m.description, "Over the water")
        checked()
        assertTrue(m.now.canSend)
    }

    @Test fun aBatchKeepsTypingAndBlocksSendUntilTheImportFinishes() = composerTest {
        val fake = FakeOutbox()
        val m = written(fake)
        val wait = kotlinx.coroutines.CompletableDeferred<Unit>()
        m.importPhotos { wait.await(); PhotoBatch(listOf(shore)) }
        runCurrent()
        assertTrue(m.now.importing)
        type(m.text, "Still writing")
        checked()
        assertFalse(m.now.canSend)
        m.send()
        assertTrue(fake.sends.isEmpty())
        wait.complete(Unit)
        checked()
        assertTrue(m.now.canSend)
        assertEquals("Still writing", m.text.text.toString())
        assertEquals(listOf(shore), fake.drafts.values.single().photos)
        m.importPhotos { null }
        checked()
        assertEquals(PhotoIssue.Read, m.now.photoIssue)
        assertEquals(listOf(shore), m.now.photos)
        assertTrue(m.now.canSend)
    }

    @Test fun sharingBeforeSetupOffersTheFolderChoiceUntilPhotosHaveADestination() = composerTest {
        val fake = FakeOutbox()
        val share = PostDraft("Bay", "", photos = listOf(shore), awaitingSetup = true)
        fake.drafts["saved"] = share
        val site = site(workedExample.copy(media = MediaRule("", "", "slug-n")))
        val m = vm(fake, "saved", site = site)
        checked()
        assertEquals(PhotoIssue.Folder, m.now.photoIssue)
        assertFalse(m.now.canSend)
        m.send()
        runCurrent()
        assertTrue(fake.sends.isEmpty())
        val saved = fake.drafts.getValue("saved")
        assertEquals(share.copy(folder = post, language = "en", awaitingSetup = false), saved)
        m.removePhoto(0)
        checked()
        assertNull(m.now.photoIssue)
        assertTrue(m.now.canSend)

        // Undo restores a saved attachment even when publishing it still needs a photo folder.
        m.undoRemoval()
        checked()
        assertEquals(saved, fake.drafts.getValue("saved"))
        assertEquals(PhotoIssue.Folder, m.now.photoIssue)
        assertFalse(m.now.canSend)
    }

    @Test fun unreadableCameraResultOffersAnotherPickWithoutCallingItASelection() = composerTest {
        val m = written(FakeOutbox())
        m.importPhotos { PhotoBatch(emptyList(), mapOf(1 to PhotoFailure.Read)) }
        checked()
        assertEquals(PhotoIssue.Read, m.now.photoIssue)
        assertTrue(m.now.photos.isEmpty())
    }

    @Test fun unreadableSinglePickOffersAnotherPick() = composerTest {
        val m = written(FakeOutbox())
        m.importPhotos(selected = 1) { PhotoBatch(emptyList(), mapOf(1 to PhotoFailure.Read)) }
        checked()
        assertEquals(PhotoIssue.Read, m.now.photoIssue)
        assertTrue(m.now.photos.isEmpty())
    }

    @Test fun aPartialPickSavesBothGoodPhotosAndReportsTheSkippedPosition() = composerTest {
        val fake = FakeOutbox()
        val m = written(fake)
        val reasons = mapOf(2 to PhotoFailure.Read)
        m.importPhotos(selected = 3) { PhotoBatch(listOf(shore, bay), reasons) }
        checked()
        assertEquals(PhotoIssue.Skipped(reasons, 3), m.now.photoIssue)
        assertEquals(listOf(shore, bay), fake.drafts.values.single().photos)
        assertTrue(m.now.canSend)
    }

    @Test fun thePickerOnlyOffersTheSpaceLeftInThePost() = composerTest {
        val m = vm(FakeOutbox())
        checked()
        m.importPhotos { PhotoBatch(List(9) { shore }) }
        checked()
        m.preparePicker()
        checked()
        assertEquals(1, m.now.picker?.room)
    }

    @Test fun loweringTheLimitKeepsThePhotosAndOnlyStopsAdding() = composerTest {
        val fake = FakeOutbox()
        val m = written(fake)
        m.importPhotos { PhotoBatch(listOf(shore, bay)) }
        checked()
        m.close()
        runCurrent()
        val lowered = vm(fake, fake.drafts.keys.single(), photoLimit = 1)
        checked()
        lowered.preparePicker()
        checked()
        assertEquals(PhotoIssue.Limit, lowered.now.photoIssue)
        assertEquals(listOf(shore, bay), lowered.now.photos)
        assertTrue(lowered.now.canSend)
    }

    @Test fun anOversizedPickerResultShowsTheLimitBeforeOpeningAnyStream() = composerTest {
        val m = vm(FakeOutbox())
        checked()
        m.importPhotos { PhotoBatch(listOf(shore, bay)) }
        checked()
        m.importPhotos(selected = 9) { error("The selection is already too large") }
        checked()
        assertEquals(PhotoIssue.Limit, m.now.photoIssue)
        assertEquals(listOf(shore, bay), m.now.photos)
        assertFalse(m.now.importing)
    }

    @Test fun editingANumberConflictIdentifiesTheImageUntilItReturnsToTheStrip() = composerTest {
        val fake = FakeOutbox()
        val profile = workedExample.copy(media = MediaRule("pictures", "/img", "slug-n"))
        val original = PostDraft("Our walk", post, language = "en", photos = listOf(shore))
        val placed = pl.rycerz.wpisnik.core.post.PostPhotos.place(profile, original, listOf(0), PictureSpot.Cursor(original.text.length)).draft
        val name = placed.photos.single().placement!!.name
        fake.drafts["saved"] = placed
        val m = vm(fake, "saved", site = site(profile), conflict = "pictures/$name")
        checked()
        assertEquals(name, m.now.takenPhoto)
        assertFalse(m.now.canSend)
        m.send()
        checked()
        assertTrue(fake.sends.isEmpty())
        assertEquals(placed.text, m.text.text.toString())
        type(m.text, original.text)
        checked()
        assertNull(m.now.takenPhoto)
        assertEquals(setOf(0), m.now.unusedPhotos)
        m.returnPhoto(0)
        checked()
        assertEquals(shore, m.now.photos.single())
        assertTrue(m.now.canSend)
        m.send()
        checked()
        assertEquals(1, fake.sends.size)
    }

    @Test fun anUnusedPhotoCanReturnToTheStripButNeverWhileStillReferenced() = composerTest {
        val fake = FakeOutbox()
        val m = written(fake)
        m.importPhotos { PhotoBatch(listOf(shore)) }
        checked()
        val text = m.text.text.toString()
        m.placePhoto(0, "Green hills")
        checked()
        val placed = m.text.text.toString()
        assertTrue(placed.contains("![Green hills]"))
        type(m.text, text)
        checked()
        type(m.text, placed)
        m.returnPhoto(0)
        checked()
        assertTrue(m.now.photos.single().placement != null)
        type(m.text, text)
        checked()
        m.returnPhoto(0)
        checked()
        assertEquals(shore.copy(description = "Green hills"), m.now.photos.single())
        assertEquals(m.now.photos, fake.drafts.values.single().photos)
        assertEquals(text, m.text.text.toString())
    }

    @Test fun deletingAnImageLineAllowsFreeingItsSlotAndUndoRestoresTheReservation() = composerTest {
        val fake = FakeOutbox()
        val m = vm(fake)
        type(m.text, "Hills")
        m.importPhotos { PhotoBatch(List(10) { shore }) }
        runCurrent()
        m.placePhoto(0, "Green hills")
        checked()
        val placed = m.text.text.toString()
        assertTrue("A real Markdown line was placed", placed.contains("![Green hills]"))
        Snapshot.sendApplyNotifications()
        runCurrent()
        type(m.text, "Hills")
        checked()
        assertEquals(setOf(0), m.now.unusedPhotos)
        type(m.text, "Hills and bay")
        assertEquals("The removal control must stay visible while typing", setOf(0), m.now.unusedPhotos)
        checked()
        m.removePhoto(0)
        checked()
        assertEquals(9, m.now.photos.size)
        assertTrue(m.now.unusedPhotos.isEmpty())
        assertEquals(9, fake.drafts.values.single().photos.size)
        m.undoRemoval()
        checked()
        assertEquals(10, m.now.photos.size)
        type(m.text, placed)
        // A late tap must not remove the photo after its Markdown was restored.
        m.removePhoto(0)
        checked()
        assertEquals(10, m.now.photos.size)
    }

    @Test fun placeUsesTheCurrentDescriptionAndTheCursorAndKeepsTheFileAfterReload() = composerTest {
        val fake = FakeOutbox()
        val m = vm(fake)
        type(m.text, "SkySea")
        m.text.edit { selection = TextRange(3) }
        m.importPhotos { PhotoBatch(listOf(shore, bay)) }
        runCurrent()
        m.placePhoto(0, "Green hills")
        checked()
        val line = "![Green hills](/media/aa/aa/aa/${shore.sha256}.webp)"
        assertEquals("Sky\n\n$line\n\nSea", m.text.text.toString())
        assertEquals(TextRange(m.text.text.indexOf("Sea")), m.text.selection)
        assertTrue(m.now.photos.first().placement != null)
        assertEquals(bay, m.now.photos.last())
        m.removePhoto(0)
        assertEquals(2, m.now.photos.size)
        m.importPhotos { PhotoBatch(List(9) { bay }) }
        checked()
        assertEquals(PhotoIssue.Limit, m.now.photoIssue)
        m.close()
        runCurrent()
        val restored = vm(fake, fake.drafts.keys.single())
        assertEquals(m.now.photos, restored.now.photos)
        assertEquals(m.text.text, restored.text.text)
    }

    @Test fun aLinkedPhotoFolderDoesNotStopSavingTheWords() = composerTest {
        val sites = SiteStore(File(tmp.root, "site"))
        val linked = selectedFolder(sites)
        val linkedPath = "writing/posts"
        val profile = workedExample.copy(
            media = MediaRule("writing/images", "/images", "slug-n"),
            folders = workedExample.folders + workedExample.folders.first().copy(path = linkedPath),
        )
        val current = linked.copy(profile = profile, generation = sites.newGeneration().name, author = ola)
        assertTrue(sites.create(current))
        val dir = File(tmp.root, "outbox")
        val box = Outbox(dir) { 0L }
        val scheduler = RecordingScheduler()
        val actions = OutboxActions(box, sites, { error("No publication") }, scheduler) { error("No send") }
        val draft = PostDraft(rain, post, language = "en")
        val id = checkNotNull(actions.saveDraft(null, draft))
        val m = vm(actions.asComposerOutbox(), id, site = current)
        m.preparePicker()
        runCurrent()
        assertEquals(id, m.now.picker?.draftId)
        m.pickerLaunched()

        // The site refreshes while the picker is in front. The saved photo folder is now a gitlink.
        assertTrue(repoDir(sites.generationDir(linked)).renameTo(repoDir(sites.generationDir(current))))
        val photo = checkNotNull(box.photos.save(ImportedPhoto(byteArrayOf(1, 2), "webp")))
        m.importPhotos { PhotoBatch(listOf(photo)) }
        checked()
        assertEquals(PhotoIssue.Folder, m.now.photoIssue)
        assertTrue(m.now.photos.isEmpty())
        m.dismissPhotoIssue()
        m.preparePicker(camera = true)
        checked()
        assertNull(m.now.picker)
        assertEquals(PhotoIssue.Folder, m.now.photoIssue)
        type(m.text, "Still writing")
        m.onBackground()
        runCurrent()
        assertEquals("Still writing", box.items.value.single().draft.text)
        assertNull(m.now.message)

        m.chooseFolder(linkedPath)
        runCurrent()
        assertEquals(post, m.now.folder)
        assertEquals(ComposerMessage.CannotSendHere, m.now.message)

        // A saved photo can predate the change. Neither a folder switch nor Undo may stall later saves.
        val other = checkNotNull(box.photos.save(ImportedPhoto(byteArrayOf(3, 4), "webp")))
        val pair = listOf(photo, other)
        val old = checkNotNull(box.saveDraft(null, draft.copy(photos = pair)))
        val saved = vm(actions.asComposerOutbox(), old, site = current)
        saved.chooseFolder(pleroma)
        runCurrent()
        assertEquals(post, saved.now.folder)
        assertEquals(PhotoIssue.Folder, saved.now.photoIssue)
        saved.removePhoto(0)
        runCurrent()
        saved.undoRemoval()
        runCurrent()
        assertEquals(pair, box.items.value.single { it.id == old }.draft.photos)

        // Once the last photo is gone, restoring one would introduce a blocked destination.
        saved.removePhoto(1)
        runCurrent()
        saved.removePhoto(0)
        runCurrent()
        saved.undoRemoval()
        runCurrent()
        assertTrue(saved.now.photos.isEmpty())
        assertEquals(PhotoIssue.Folder, saved.now.photoIssue)
        type(saved.text, "The tide turned")
        saved.onBackground()
        runCurrent()
        assertEquals("The tide turned", box.items.value.single { it.id == old }.draft.text)
        assertNull(saved.now.message)

        // Existing edits retain the original photo rule even if the current settings point elsewhere.
        val existing = Real(actions, dir, scheduler, current, box).existing()
        val original = checkNotNull(existing.opened).initial
        val edit = original.copy(draft = original.draft.copy(photos = listOf(photo)))
        val editId = checkNotNull(existing.saveEdit(null, edit))
        val editor = vm(existing, editId, site = current.copy(profile = workedExample))
        editor.placePhoto(0, "Coast")
        checked()
        assertEquals(PhotoIssue.Folder, editor.now.photoIssue)
        assertEquals(edit.draft.text, editor.text.text.toString())
        assertNull(editor.now.photos.single().placement)
    }

    @Test fun thePickerWaitsForAnAcknowledgedDraftAndDoesNotLaunchAfterAFailedSave() = composerTest {
        val fake = FakeOutbox()
        fake.failSave = { true }
        val m = vm(fake)
        input(m.text, rain)
        m.preparePicker()
        runCurrent()
        assertNull(m.now.picker)
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        fake.failSave = { false }
        m.retrySave()
        runCurrent()
        m.preparePicker()
        runCurrent()
        assertEquals(fake.drafts.keys.single(), requireNotNull(m.now.picker).draftId)
        assertEquals(rain, fake.drafts.values.single().text)
    }

    /** A composer with a valid post typed and checked, ready to send. */
    private fun TestScope.written(fake: FakeOutbox, site: Site? = site()): ComposerViewModel {
        val m = vm(fake, site = site)
        type(m.text, rain)
        checked()
        assertTrue(m.now.canSend)
        return m
    }

    private class Real(val actions: OutboxActions, val dir: File, val scheduler: RecordingScheduler, val site: Site, val box: Outbox)

    private fun real(): Real {
        val site = site()
        val sites = SiteStore(File(tmp.root, "site"))
        assertTrue(sites.create(site))
        val cache = PostCache(File(tmp.root, "post-cache.json"))
        val scheduler = RecordingScheduler()
        val dir = File(tmp.root, "outbox")
        val box = Outbox(dir) { 7L * 24 * 3600 * 1_000_000_000L }
        val actions = OutboxActions(box, sites, { cache }, scheduler) {
            OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
        }
        return Real(actions, dir, scheduler, site, box)
    }

    private val savedPath = "$post/coast.md"

    private fun Real.existing(source: String = "---\ntitle: \"Pier\"\ntags: [\"bay\"]\n---\n\nFog\n\n![Pier](/media/pier.jpg)\n",
        path: String = savedPath,
    ): ComposerOutbox {
        val bytes = source.encodeToByteArray()
        val entry = TreeEntry(path, Publishers.blobId(bytes), 0x81a4)
        val image = TreeEntry("public/media/pier.jpg", "1".repeat(40), 0x81a4)
        val key = box.revisions.capture(Destination(address, "main"), site.profile, entry, bytes, listOf(entry, image))!!
        return actions.editComposer(box, key, box.revisions.open(key)!!)
    }

    @Test fun formattingIsAViewChoiceUntilACommandChangesTheSource() = composerTest {
        val env = real()
        val m = vm(env.existing(), startFormatted = true)
        checked()
        assertTrue(m.now.formatted)
        val before = m.text.text.toString()
        m.text.edit { selection = TextRange(3, 0) }
        m.toggleFormatting()
        assertFalse(m.now.formatted)
        m.toggleFormatting()
        checked()
        assertEquals(TextRange(3, 0), m.text.selection)
        assertEquals(before, m.text.text.toString())
        assertTrue(env.actions.items.value.isEmpty())
        assertFalse(m.now.canSend)
    }

    @Test fun formattingAnExistingPostPreservesItsHeaderAndWritesOnlyTheIntendedEdit() = composerTest {
        val env = real()
        val source = "---\r\ntitle: Old\r\ncustom:  12\r\n---\r\n\r\nAt the pier. Fog."
        val m = vm(env.existing(source))
        assertFalse(m.now.formatted)
        m.toggleFormatting()
        val start = m.text.text.indexOf("pier")
        m.text.edit { selection = TextRange(start, start + 4) }
        m.format(Format.Bold, FormatTarget(m.text))
        Snapshot.sendApplyNotifications()
        checked()
        val id = env.actions.items.value.single().id
        assertEquals("\nAt the **pier**. Fog.", env.box.loadEdit(id)!!.draft.text)
        m.send()
        runCurrent()
        assertTrue(m.now.closed)
        val restarted = Outbox(env.dir) { 0L }
        val run = restarted.beginRun()!!
        try {
            val claim = restarted.claim(run, 10, Long.MAX_VALUE).single()
            assertEquals(source.replace("pier", "**pier**"), restarted.payload(run, claim)!!.single().bytes.decodeToString())
        } finally {
            restarted.endRun(run)
        }
    }

    @Test fun formattingSurvivesAutosaveRestoreAndSendWithTheSameWordsAndLink() = composerTest {
        val fake = FakeOutbox()
        val m = vm(fake, startFormatted = true)
        type(m.text, "At the pier. [Map](https://example.org/a)")
        checked()
        m.text.edit { selection = TextRange(11, 7) }
        m.format(Format.Italic, FormatTarget(m.text))
        val expected = "At the *pier*. [Map](https://example.org/a)"
        assertEquals(expected, m.text.text.toString())
        assertEquals(TextRange(12, 8), m.text.selection)
        m.onBackground()
        runCurrent()
        val id = fake.drafts.keys.single()
        assertEquals(expected, fake.drafts[id]!!.text)
        m.close()
        runCurrent()
        val resumed = vm(fake, id)
        checked()
        assertEquals(expected, resumed.text.text.toString())
        resumed.send()
        runCurrent()
        assertEquals(expected, fake.sends.single().draft!!.text)
    }

    @Test fun formattingRestoresTheReversedSelectionWhenTheEditorResumes() = composerTest {
        val m = written(FakeOutbox())
        m.text.edit { selection = TextRange(11, 7) }
        m.rememberSelection()
        m.text.edit { selection = TextRange(11) }
        m.restoreSelection()
        assertEquals(TextRange(11, 7), m.text.selection)
    }

    @Test fun formattingAcceptsAllSixCurrentCommandsBeforeFreezing() = composerTest {
        for (kind in Format.entries) {
            val m = written(FakeOutbox())
            m.toggleFormatting()
            m.text.edit { selection = TextRange(0, 4) }
            val fresh = FormatTarget(m.text)
            val edit = checkNotNull(fresh.parsed.format(kind, fresh.selection))
            m.format(kind, fresh)
            val result = rain.replaceRange(edit.from, edit.to, edit.replacement)
            assertTrue(kind.name, result != rain)
            assertEquals(kind.name, result, m.text.text.toString())
            assertEquals(kind.name, edit.selection, m.text.selection)
            m.format(kind, fresh)
            assertEquals(kind.name, result, m.text.text.toString())
        }
    }

    @Test fun formattingRejectsEveryStaleOrFrozenCommand() = composerTest {
        val fake = FakeOutbox()
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        val m = written(fake)
        m.toggleFormatting()
        m.text.edit { selection = TextRange(0, 4) }
        val target = FormatTarget(m.text)
        fun refused() {
            val selection = m.text.selection
            for (kind in Format.entries) {
                m.format(kind, target)
                assertEquals(rain, m.text.text.toString())
                assertEquals(selection, m.text.selection)
            }
        }
        m.text.edit { selection = TextRange(6) }
        refused()
        m.text.edit { selection = TextRange(0, 4) }
        val fresh = FormatTarget(m.text)
        fun refusesCurrent() {
            for (kind in Format.entries) m.format(kind, fresh)
            assertEquals(rain, m.text.text.toString())
            assertEquals(TextRange(0, 4), m.text.selection)
        }
        m.toggleFormatting()
        refusesCurrent()
        m.toggleFormatting()
        m.send()
        refusesCurrent()
        runCurrent()
        assertTrue(m.now.author != null)
        refusesCurrent()
        m.dismissAuthor()
        m.close()
        refusesCurrent()
        runCurrent()
        refusesCurrent()
    }

    @Test fun formattingLeavesPhotoPlacementAndUndoOnTheSameSource() = composerTest {
        val fake = FakeOutbox()
        val m = vm(fake, startFormatted = true)
        type(m.text, "SkySea")
        m.text.edit { selection = TextRange(0, 3) }
        m.format(Format.Bold, FormatTarget(m.text))
        m.text.edit { selection = TextRange(7) }
        m.importPhotos { PhotoBatch(listOf(shore)) }
        runCurrent()
        m.toggleFormatting()
        m.toggleFormatting()
        m.placePhoto(0, "Green hills")
        checked()
        val line = "![Green hills](/media/aa/aa/aa/${shore.sha256}.webp)"
        val placed = "**Sky**\n\n$line\n\nSea"
        assertEquals(placed, m.text.text.toString())
        assertEquals(TextRange(placed.indexOf("Sea")), m.text.selection)
        m.toggleFormatting()
        m.text.undoState.undo()
        assertEquals("**Sky**Sea", m.text.text.toString())
        m.text.undoState.redo()
        assertEquals(placed, m.text.text.toString())
        m.close()
        runCurrent()
        val reopened = vm(fake, fake.drafts.keys.single(), startFormatted = true)
        assertEquals(placed, reopened.text.text.toString())
        assertTrue(reopened.now.photos.single().placement != null)
    }

    @Test fun formattingStaysPlainOnMdxEvenWithPreferenceEnabled() = composerTest {
        val env = real()
        val m = vm(env.existing(path = "$post/coast.mdx"), startFormatted = true)
        val before = m.text.text.toString()
        m.toggleFormatting()
        assertFalse(m.now.formattingAvailable)
        assertFalse(m.now.formatted)
        for (kind in Format.entries) m.format(kind, FormatTarget(m.text))
        assertEquals(before, m.text.text.toString())
        assertTrue(env.actions.items.value.isEmpty())
    }

    @Test fun existingOpeningAndClosingLeavesNoDraft() = composerTest {
        val env = real()
        val m = vm(env.existing())
        assertEquals("Pier", m.title.text.toString())
        assertTrue(m.text.text.toString().endsWith("#bay"))
        assertFalse(m.now.canSend)
        m.chooseFolder(pleroma)
        assertEquals(post, m.now.folder)
        m.close()
        runCurrent()
        assertTrue(m.now.closed)
        assertTrue(env.actions.items.value.isEmpty())
    }

    @Test fun existingUpdateUsesTheOriginalPathAndRetainsAnExplicitEmptyTitle() = composerTest {
        val env = real()
        val binding = env.existing("---\ntitle: \"\"\n---\n\nOld\n")
        val m = vm(binding)
        type(m.text, "New")
        checked()
        val id = env.actions.items.value.single().id
        assertEquals("", env.box.loadEdit(id)!!.draft.title)
        assertTrue(m.now.canSend)
        type(m.title, "New heading")
        checked()
        m.send()
        runCurrent()
        assertTrue(m.now.closed)
        val restarted = Outbox(env.dir) { 0L }
        val run = restarted.beginRun()!!
        try {
            val claim = restarted.claim(run, 10, Long.MAX_VALUE).single()
            assertEquals(savedPath, claim.path)
            assertEquals(savedPath, claim.change!!.original.path)
        } finally {
            restarted.endRun(run)
        }
    }

    @Test fun existingClearedFieldsShowExactlyWhatUpdateWrites() = composerTest {
        val env = real()
        val binding = env.existing("---\ntitle: Old\ndescription: Short\ntags: [\"bay\"]\n---\n\nAt the pier. Fog.")
        val m = vm(binding)
        type(m.title, "")
        checked()
        assertEquals("At the pier", m.now.autoTitle)
        assertEquals("Short", m.description.text.toString())
        type(m.description, "")
        type(m.text, "\nLow tide. Mist.\n\n#bay")
        checked()
        assertEquals("Low tide", m.now.autoTitle)
        assertEquals("Low tide. Mist.", m.now.autoDescription)
        assertTrue(m.now.canSend)
        val expected = "---\ntitle: ${m.now.autoTitle}\ndescription: ${m.now.autoDescription}\ntags: [\"bay\"]\n---\n\nLow tide. Mist."
        m.send()
        runCurrent()
        assertTrue(m.now.closed)
        val restarted = Outbox(env.dir) { 0L }
        val run = restarted.beginRun()!!
        try {
            val claim = restarted.claim(run, 10, Long.MAX_VALUE).single()
            assertEquals(expected, restarted.payload(run, claim)!!.single().bytes.decodeToString())
        } finally {
            restarted.endRun(run)
        }
    }

    @Test fun existingClearedFieldsWithoutProseNeedTextInsteadOfAFormatWarning() = composerTest {
        val m = vm(real().existing("---\ntitle: Old\ndescription: Short\n---\n\n"))
        type(m.title, "")
        type(m.description, " ")
        checked()
        assertNull(m.now.updateIssue)
        assertEquals(FieldError.Required, m.now.errors[ComposerField.Title])
        assertEquals(FieldError.Required, m.now.errors[ComposerField.Description])
        assertTrue(m.now.fieldsOpen)
        assertFalse(m.now.canSend)
        type(m.text, "Rain")
        checked()
        assertTrue(m.now.canSend)
        assertEquals("Rain", m.now.autoTitle)
        assertEquals("Rain", m.now.autoDescription)
    }

    @Test fun existingDescriptionRemovalUndoAndPlacePersistTheSamePhoto() = composerTest {
        val env = real()
        val binding = env.existing()
        val m = vm(binding)
        m.describeOriginal(0, "Sea")
        runCurrent()
        val id = env.actions.items.value.single().id
        assertEquals("Sea", env.box.loadEdit(id)!!.strip.single().description)
        m.removeOriginal(0)
        runCurrent()
        assertTrue(env.box.loadEdit(id)!!.strip.isEmpty())
        m.undoRemoval()
        runCurrent()
        assertEquals("Sea", m.now.originals.single().description)
        m.close()
        runCurrent()
        val again = vm(binding, id)
        assertEquals("Sea", again.now.originals.single().description)
        again.placeOriginal(0, "Sunset")
        checked()
        assertTrue(again.now.originals.isEmpty())
        assertTrue(again.now.canSend)
        assertEquals(1, again.now.originalCount)
        val saved = env.box.loadEdit(id)!!
        assertTrue(saved.strip.isEmpty())
        assertTrue(saved.draft.text, "![Sunset](/media/pier.jpg)" in saved.draft.text)
        assertTrue(saved.draft.text.endsWith("#bay"))
    }

    @Test fun existingPicturesMoveBetweenTheirGridsAndTheStrip() = composerTest {
        val env = real()
        fun image(name: String) = "![$name](/media/$name.jpg)"
        val m = vm(env.existing("---\ntitle: Fog\n---\n\nFog\n\n${image("one")}\n${image("two")}\n\nSun\n\n${image("three")}\n"))
        fun lines() = PostPictures.groups(m.text.text.toString()).flatMap { it.lines }
        assertEquals(setOf("/media/one.jpg", "/media/two.jpg", "/media/three.jpg"), m.now.pictures.keys)
        assertEquals(listOf("three"), m.now.originals.map { it.description })

        m.dropPicture(PictureSource.Original(0), PictureSpot.Beside(lines().first().start, after = true))
        checked()
        assertTrue(m.now.originals.isEmpty())
        assertEquals("\nFog\n\n${image("one")}\n${image("three")}\n${image("two")}\n\nSun", m.text.text.toString())
        m.dropPicture(PictureSource.InText(lines().last()), null)
        m.describeInText(lines().first(), "[1]")
        checked()
        assertEquals(listOf("two"), m.now.originals.map { it.description })
        val id = env.actions.items.value.single().id
        assertEquals(m.now.originals, env.box.loadEdit(id)!!.strip)
        assertTrue(m.now.canSend)

        // A picture taken out for good, then brought back in both ways.
        val before = m.text.text.toString()
        m.removeInText(lines().last())
        checked()
        assertEquals("\nFog\n\n![\\[1\\]](/media/one.jpg)\n\nSun", m.text.text.toString())
        assertEquals(2, m.now.originalCount)
        m.undoRemoval()
        checked()
        assertEquals(before, m.text.text.toString())
        m.removeInText(lines().last())
        type(m.text, "Rain")
        m.undoRemoval()
        checked()
        assertEquals("Rain", m.text.text.toString())
        assertEquals(listOf("two", "three"), m.now.originals.map { it.description })
        assertEquals(env.box.loadEdit(id)!!.strip, m.now.originals)
    }

    @Test fun existingUndoUsesTheOriginalOrderAfterPlacingAnEarlierPhoto() = composerTest {
        val env = real()
        val m = vm(env.existing("---\ntitle: Fog\n---\n\nFog\n\n![One](/media/pier.jpg)\n![Two](/media/pier.jpg)\n![Three](/media/pier.jpg)\n"))
        assertEquals(3, m.now.originals.size)
        m.removeOriginal(1)
        runCurrent()
        m.placeOriginal(0, "One")
        runCurrent()
        m.undoRemoval()
        checked()
        assertEquals(listOf("Two", "Three"), m.now.originals.map { it.description })
        assertEquals(m.now.originals, env.box.loadEdit(env.actions.items.value.single().id)!!.strip)
    }

    @Test fun existingFailedSaveCanRetryAnEditWithOnlyAnAltTextChange() = composerTest {
        val env = real()
        val actual = env.existing()
        var fail = true
        val binding = object : ComposerOutbox by actual {
            override fun saveEdit(id: String?, edit: pl.rycerz.wpisnik.core.post.PostEdit) =
                if (fail) null else actual.saveEdit(id, edit)
        }
        val m = vm(binding)
        m.describeOriginal(0, "Sea")
        runCurrent()
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        assertTrue(env.actions.items.value.isEmpty())
        fail = false
        m.retrySave()
        runCurrent()
        val id = env.actions.items.value.single().id
        assertEquals("Sea", env.box.loadEdit(id)!!.strip.single().description)
    }

    @Test fun existingPickerSavesAnIdAndLeavesOnlyTheUnoccupiedSlots() = composerTest {
        val env = real()
        val m = vm(env.existing())
        m.preparePicker(camera = true)
        runCurrent()
        val picker = requireNotNull(m.now.picker)
        assertEquals(9, picker.room)
        assertEquals(env.actions.items.value.single().id, picker.draftId)
        assertEquals("Pier", env.box.loadEdit(picker.draftId!!)!!.strip.single().description)
    }

    @Test fun existingUnfinishedBlockDoesNotConsumeAnEditedTag() = composerTest {
        val env = real()
        val m = vm(env.existing())
        type(m.text, "A new body\n\n```\ncode\n#lake")
        checked()
        assertFalse(m.now.canSend)
        assertEquals(UpdateIssue.AmbiguousTags, m.now.updateIssue)
        m.placeOriginal(0, "Pier")
        checked()
        assertEquals(UpdateIssue.AmbiguousTags, m.now.updateIssue)
        assertEquals(1, m.now.originals.size)
        m.close()
        runCurrent()
        assertEquals(m.text.text.toString(), env.box.loadEdit(env.actions.items.value.single().id)!!.draft.text)
    }

    private fun records(dir: File) = dir.list()!!.filter { it.endsWith(".json") }

    @Test fun noOutboxCallRunsOnTheMainDispatcher() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.drafts["d7"] = PostDraft("Rain over the old bridge.", post, language = "en")
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        val m = vm(fake, id = "d7")
        type(m.text, rain)
        advanceTimeBy(1_000)
        type(m.text, "$rain Later.")
        m.onBackground()
        runCurrent()
        checked()
        m.send()
        runCurrent()
        fake.sendAnswer = { _, _ -> SendOutcome.WriteFailed }
        m.saveAuthorAndSend("Ola Nowak", "ola@example.org")
        runCurrent()
        type(m.text, "")
        m.close()
        runCurrent()
        assertTrue(m.now.closed)
        assertEquals(listOf("draft", "save", "save", "send", "save", "send", "discard"), fake.calls.map { it.kind })
        assertTrue(fake.calls.toString(), fake.calls.all { it.onIo })
        // The author is handed to the settings queue in the Save handler, on the main thread; the queue writes it.
        assertEquals(listOf("site" to true, "author" to false, "cure" to true), onIo)
    }

    @Test fun backgroundAndCloseFlush() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = vm(fake)
        type(m.text, "One")
        advanceTimeBy(1_000)
        m.text.setTextAndPlaceCursorAtEnd("One two")          // not yet seen through the snapshot system
        m.onBackground()
        runCurrent()
        advanceTimeBy(500)
        m.text.setTextAndPlaceCursorAtEnd("One two three")
        m.close()
        runCurrent()
        assertEquals(listOf(Triple(0L, null, "One"), Triple(1_000L, "d1", "One two"), Triple(1_500L, "d1", "One two three")),
            fake.saves.map { Triple(it.at, it.id, it.draft!!.text) })
        assertTrue(m.now.closed)
        assertEquals(Busy.Closing, m.now.busy)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(3, fake.calls.size)
    }

    @Test fun editsDuringSendAreRefused() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.sendAnswer = { _, _ -> SendOutcome.WriteFailed }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(fake, io = io, site = site(withDraftRule))
        type(m.text, rain)
        checked()
        io.hold()
        m.send()
        runCurrent()
        assertEquals(Busy.Sending, m.now.busy)
        assertFalse(m.now.canSend)
        input(m.text, "$rain And more.")
        input(m.title, "A title")
        input(m.description, "A description")
        m.chooseFolder(pleroma)
        m.chooseLanguage("pl")
        m.chooseDraft(true)
        m.onBackground()
        m.close()
        m.send()
        m.retrySave()
        runCurrent()
        assertEquals(rain, m.text.text.toString())
        assertEquals("", m.title.text.toString())
        assertEquals("", m.description.text.toString())
        assertEquals(Triple(post, "en", false), Triple(m.now.folder, m.now.language, m.now.draft))
        assertEquals(Busy.Sending, m.now.busy)

        io.release()
        runCurrent()
        val sent = PostDraft(rain, post, language = "en")
        assertEquals(listOf(FakeOutbox.Call("save", null, sent, 0, true), FakeOutbox.Call("save", "d1", sent, 300, true),
            FakeOutbox.Call("send", "d1", sent, 300, true)), fake.calls)
        assertNull(m.now.busy)
        assertEquals(ComposerMessage.SendFailed, m.now.message)
        assertFalse(m.now.closed)
        Snapshot.sendApplyNotifications()        // a late notification finds nothing to take
        runCurrent()
        assertEquals(rain, m.text.text.toString())
        assertEquals(3, fake.calls.size)

        // The editor takes edits again.
        type(m.text, "$rain Later.")
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(PostDraft("$rain Later.", post, language = "en"), fake.saves.last().draft)
    }

    @Test fun doubleSendQueuesOnce() = composerTest {
        val env = real()
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(env.actions.asComposerOutbox(), io = io, site = env.site)
        type(m.text, rain)
        checked()
        io.hold()
        m.send()
        m.send()
        runCurrent()
        m.send()
        io.release()
        runCurrent()
        m.send()
        runCurrent()
        assertTrue(m.now.closed)
        val item = env.actions.items.value.single()
        assertTrue(item.state is OutboxState.Waiting)
        assertEquals(PostDraft(rain, post, language = "en"), item.draft)
        assertEquals(listOf("${item.id}.json"), records(env.dir))
        assertEquals(listOf("afterSend PT5S", "afterSend PT0S"), env.scheduler.calls)
    }

    @Test fun queuedClosesAndNothingFollows() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = written(fake)
        m.send()
        runCurrent()
        assertTrue(m.now.closed)
        assertEquals(Busy.Sending, m.now.busy)
        assertNull(m.now.message)
        assertEquals(listOf("save", "save", "send"), fake.calls.map { it.kind })
        type(m.text, "")
        advanceTimeBy(10_000)
        m.onBackground()
        m.close()
        m.retrySave()
        m.send()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(3, fake.calls.size)
    }

    @Test fun noAuthorOpensTheAuthorDialog() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        val m = written(fake)
        m.send()
        runCurrent()
        val ask = m.now.author!!
        assertEquals(AuthorAsk(ask.editId, saving = false, failed = false), ask)
        assertNull(m.now.busy)
        assertFalse(m.now.closed)
        assertNull(m.now.message)
        assertEquals(rain, m.text.text.toString())
        m.dismissAuthor()
        runCurrent()
        assertNull(m.now.author)
        m.send()
        runCurrent()
        assertNotEquals(ask.editId, m.now.author!!.editId)
        assertEquals(2, fake.sends.size)
        assertEquals(emptyList<Identity>(), authors)
    }

    @Test fun refusedFieldProblemsMarkTheFields() = composerTest {
        val cases = listOf(
            listOf(Problem.TitleTooLong(60, 75)) to mapOf(ComposerField.Title to FieldError.TitleTooLong(60, 75)),
            listOf(Problem.Missing("title"), Problem.Missing("description")) to
                mapOf(ComposerField.Title to FieldError.Required, ComposerField.Description to FieldError.Required),
            listOf(Problem.Missing("language")) to mapOf(ComposerField.Language to FieldError.Required),
        )
        for ((problems, expected) in cases) {
            val fake = FakeOutbox { currentTime }
            fake.sendAnswer = { _, _ -> SendOutcome.Refused(problems) }
            val m = written(fake)
            assertFalse(m.now.fieldsOpen)
            m.send()
            runCurrent()
            assertEquals(expected, m.now.errors)
            assertEquals(ComposerField.Language !in expected, m.now.fieldsOpen)
            assertFalse(m.now.canSend)
            assertNull(m.now.busy)
            assertNull(m.now.message)
            assertFalse(m.now.closed)
            assertEquals(rain, m.text.text.toString())
        }
    }

    @Test fun refusedFolderProblemsCannotSendHere() = composerTest {
        for (problem in listOf(Problem.BadTitleLimit, Problem.DraftNotOffered, Problem.UnknownFolder, Problem.Unrenderable)) {
            val fake = FakeOutbox { currentTime }
            fake.sendAnswer = { _, _ -> SendOutcome.Refused(listOf(problem)) }
            val m = written(fake)
            m.send()
            runCurrent()
            assertEquals(problem.toString(), ComposerMessage.CannotSendHere, m.now.message)
            assertEquals(emptyMap<ComposerField, FieldError>(), m.now.errors)
            assertNull(m.now.busy)
            assertFalse(m.now.closed)
            assertTrue(m.now.canSend)
            assertEquals(rain, m.text.text.toString())
            m.messageShown(m.now.messageId)
            runCurrent()
            assertNull(m.now.message)
        }
    }

    @Test fun noFreeNameAsksForAnotherTitle() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.sendAnswer = { _, _ -> SendOutcome.NoFreeName }
        val m = written(fake)
        m.send()
        runCurrent()
        assertEquals(ComposerMessage.NoFreeName, m.now.message)
        assertNull(m.now.busy)
        assertFalse(m.now.closed)
        assertEquals(rain, m.text.text.toString())
    }

    @Test fun failuresShowSendFailed() = composerTest {
        for (outcome in listOf(SendOutcome.NoSite, SendOutcome.NotADraft, SendOutcome.NotScheduled, SendOutcome.WriteFailed)) {
            val fake = FakeOutbox { currentTime }
            fake.sendAnswer = { _, _ -> outcome }
            val m = written(fake)
            m.send()
            runCurrent()
            assertEquals(outcome.toString(), ComposerMessage.SendFailed, m.now.message)
            assertNull(m.now.busy)
            assertFalse(m.now.closed)
            assertNull(m.now.author)
            type(m.text, "$rain Again.")
            assertEquals("$rain Again.", m.text.text.toString())
        }
    }

    @Test fun failedSaveBeforeSendOffersRetry() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = written(fake)
        fake.failSave = { true }
        m.send()
        runCurrent()
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        assertNull(m.now.busy)
        assertFalse(m.now.closed)
        assertEquals(emptyList<FakeOutbox.Call>(), fake.sends)
        fake.failSave = { false }
        m.retrySave()
        runCurrent()
        assertTrue(m.now.closed)
        assertEquals(listOf(null, "d1", "d1"), fake.saves.map { it.id })   // the retry found the revision saved
        assertEquals(listOf(FakeOutbox.Call("send", "d1", PostDraft(rain, post, language = "en"), 300, true)), fake.sends)
    }

    @Test fun failedAutosaveRetriesFromTheMessage() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.failSave = { true }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(fake, io = io)
        type(m.text, "Hello")
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        advanceTimeBy(10_000)
        type(m.text, "Hello there")
        m.onBackground()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, fake.saves.size)

        fake.failSave = { false }
        io.hold()
        m.retrySave()
        runCurrent()
        assertEquals(Busy.Saving, m.now.busy)
        assertEquals(ComposerMessage.SaveFailed, m.now.message)     // until a save succeeds
        type(m.text, "Hello there!")
        assertEquals("Hello there", m.text.text.toString())
        io.release()
        runCurrent()
        assertNull(m.now.busy)
        assertNull(m.now.message)
        assertEquals(listOf(null to "Hello", null to "Hello there"), fake.saves.map { it.id to it.draft!!.text })
        m.retrySave()
        runCurrent()
        assertEquals(2, fake.saves.size)

        // Automatic saves run again.
        type(m.text, "Hello there, all")
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals("d1" to "Hello there, all", fake.saves.last().let { it.id to it.draft!!.text })
        assertEquals(setOf("d1"), fake.drafts.keys)
    }

    @Test fun closeKeepsTitleOnlyAndDescriptionOnlyDrafts() = composerTest {
        val fake = FakeOutbox { currentTime }
        val titled = vm(fake)
        type(titled.title, "Bridge")
        titled.close()
        runCurrent()
        assertTrue(titled.now.closed)
        assertEquals(PostDraft("", post, title = "Bridge", language = "en"), fake.drafts.getValue("d1"))

        val described = vm(fake)
        type(described.description, "A short note")
        advanceTimeBy(1_000)
        described.description.setTextAndPlaceCursorAtEnd("A short note about the bridge")
        described.close()
        runCurrent()
        assertTrue(described.now.closed)
        assertEquals(PostDraft("", post, description = "A short note about the bridge", language = "en"),
            fake.drafts.getValue("d2"))
        assertTrue(fake.calls.none { it.kind == "discard" })
    }

    @Test fun closeDiscardsWhenAllBlank() = composerTest {
        val fake = FakeOutbox { currentTime }
        val untouched = vm(fake)
        untouched.chooseFolder(pleroma)
        runCurrent()
        untouched.close()
        runCurrent()
        assertTrue(untouched.now.closed)
        assertEquals(emptyList<FakeOutbox.Call>(), fake.calls)

        val cleared = vm(fake)
        type(cleared.text, "Hello")
        type(cleared.title, "Hi")
        advanceTimeBy(1_000)
        type(cleared.text, "  \n")
        type(cleared.title, "")
        cleared.close()
        runCurrent()
        assertTrue(cleared.now.closed)
        assertEquals(listOf("save", "discard"), fake.calls.map { it.kind })
        assertEquals("d1", fake.calls.last().id)
        assertEquals(emptyMap<String, PostDraft>(), fake.drafts)
    }

    @Test fun closeAfterFailedSaveStays() = composerTest {
        val fake = FakeOutbox { currentTime }
        var failing = 1
        fake.failSave = { failing-- > 0 }           // the disk recovers right after the first save
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(fake, io = io)
        io.holdNext()
        type(m.text, "Hello")                      // the first save waits
        m.close()                                  // queued behind it
        runCurrent()
        io.release()
        runCurrent()
        assertFalse(m.now.closed)
        assertNull(m.now.busy)
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        assertEquals("Hello", m.text.text.toString())
        assertEquals(1, fake.saves.size)
        m.messageShown(m.now.messageId)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        assertEquals(1, fake.saves.size)
        m.retrySave()
        runCurrent()
        assertTrue(m.now.closed)
        assertEquals(listOf(null, null), fake.saves.map { it.id })
        assertEquals(setOf("d1"), fake.drafts.keys)
    }

    @Test fun authorFailureKeepsValuesAndDoesNotSend() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        authorAnswer = false
        val m = written(fake)
        m.send()
        runCurrent()
        val ask = m.now.author!!
        m.saveAuthorAndSend(" Ola Nowak ", " ola@example.org ")
        assertEquals(ask.copy(saving = true), m.now.author)
        runCurrent()
        assertEquals(AuthorAsk(ask.editId, saving = false, failed = true), m.now.author)
        assertEquals(listOf(ola), authors)
        assertEquals(0, cures)
        assertEquals(1, fake.sends.size)
        assertNull(m.now.busy)
        assertFalse(m.now.closed)
    }

    @Test fun authorSuccessAfterDismissStoresButDoesNotSend() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(fake, io = io)
        type(m.text, rain)
        checked()
        m.send()
        runCurrent()
        assertTrue(m.now.author != null)
        settingsIo.hold()
        m.saveAuthorAndSend("Ola Nowak", "ola@example.org")
        runCurrent()
        assertTrue(m.now.author!!.saving)
        m.dismissAuthor()
        runCurrent()
        assertNull(m.now.author)
        settingsIo.release()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf(ola), authors)
        assertEquals(0, cures)
        assertEquals(1, fake.sends.size)
        assertNull(m.now.author)
        assertNull(m.now.busy)
        assertFalse(m.now.closed)
    }

    @Test fun authorSuccessSendsOnce() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        val m = written(fake)
        m.send()
        runCurrent()
        fake.sendAnswer = { id, _ -> SendOutcome.Queued(id, "src/content/post/rain.md") }
        m.saveAuthorAndSend("Ola Nowak", "ola@example.org")
        m.saveAuthorAndSend("Ola Nowak", "ola@example.org")
        runCurrent()
        assertEquals(listOf(ola), authors)
        assertEquals(1, cures)
        val sent = PostDraft(rain, post, language = "en")
        assertEquals(listOf("d1" to sent, "d1" to sent), fake.sends.map { it.id to it.draft })
        assertNull(m.now.author)
        assertTrue(m.now.closed)
    }

    @Test fun reopenedDraftIsNotRetargeted() = composerTest {
        val env = real()
        val gone = PostDraft("$rain\n\n#bridge\n", "src/content/gone", title = "Rain", description = "Wet",
            language = "de", draft = true)
        val goneId = env.actions.saveDraft(null, gone)!!
        val m = vm(env.actions.asComposerOutbox(), id = goneId, site = env.site)
        checked()
        assertTrue(m.now.loaded)
        assertEquals(Triple(gone.text, "Rain", "Wet"),
            Triple(m.text.text.toString(), m.title.text.toString(), m.description.text.toString()))
        assertEquals("src/content/gone", m.now.folder)
        assertFalse(m.now.folderKnown)
        assertEquals("de", m.now.language)
        assertFalse(m.now.languageShown)
        assertTrue(m.now.draft)
        assertFalse(m.now.draftAllowed)
        assertTrue(m.now.visibilityShown)
        assertEquals("", m.now.autoTitle)
        assertTrue(m.now.canSend)
        m.send()
        runCurrent()
        assertEquals(ComposerMessage.CannotSendHere, m.now.message)
        assertFalse(m.now.closed)
        assertEquals(gone, env.actions.items.value.single { it.id == goneId }.draft)

        // The folder is there, but no longer offers Draft (the language alone: removedLanguageAloneCannotBeSent).
        val ruleGone = gone.copy(folder = post, language = "en")
        val ruleGoneId = env.actions.saveDraft(null, ruleGone)!!
        val n = vm(env.actions.asComposerOutbox(), id = ruleGoneId, site = env.site)
        checked()
        assertEquals(post, n.now.folder)
        assertTrue(n.now.folderKnown)
        assertEquals("en", n.now.language)
        assertTrue(n.now.languageShown)
        assertEquals(listOf("en", "pl"), n.now.languages)
        assertTrue(n.now.draft)
        assertFalse(n.now.draftAllowed)
        assertEquals("Rain", n.title.text.toString())
        n.send()
        runCurrent()
        assertEquals(ComposerMessage.CannotSendHere, n.now.message)
        assertEquals(ruleGone, env.actions.items.value.single { it.id == ruleGoneId }.draft)
        assertEquals(2, records(env.dir).size)
    }

    @Test fun newDraftFollowsDecisionFive() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = vm(fake, site = site(withDraftRule), defaultLanguage = "pl")
        val s = m.now
        assertTrue(s.loaded)
        assertEquals(post, s.folder)
        assertEquals(listOf(pleroma, post), s.folders)
        assertTrue(s.folderKnown)
        assertEquals("pl", s.language)
        assertTrue(s.languageShown)
        assertTrue(s.visibilityShown)
        assertTrue(s.draftAllowed)
        assertFalse(s.draft)
        assertEquals(60, s.titleLimit)
        assertTrue(s.hasDescription)
        assertEquals("en", vm(fake, defaultLanguage = "de").now.language)

        m.chooseDraft(true)
        m.chooseLanguage("en")
        assertTrue(m.now.draft)
        m.chooseFolder(pleroma)           // offers "en" but no Draft
        runCurrent()
        assertEquals(Triple(pleroma, "en", false), Triple(m.now.folder, m.now.language, m.now.draft))
        assertFalse(m.now.draftAllowed)
        m.chooseDraft(true)
        assertFalse(m.now.draft)
        assertEquals(emptyList<FakeOutbox.Call>(), fake.calls)   // nothing authored yet
        type(m.text, rain)
        assertEquals(listOf(PostDraft(rain, pleroma, language = "en")), fake.saves.map { it.draft })
    }

    @Test fun changingFolderUsesTheVersionJustCheckedInSettings() = composerTest {
        val fake = FakeOutbox { currentTime }
        var current = site()
        val m = vm(fake, readSite = { current })
        val url = "https://git.example.org/notes.git"
        val child = ChildRepository(pleroma, url, null, url, null, "main",
            "1".repeat(40), "2".repeat(40), "notes", "key", null)
        current = current.copy(children = listOf(child))
        m.reloadFolders()
        runCurrent()
        m.chooseFolder(pleroma)
        assertEquals(post, m.now.folder)
        assertEquals(listOf(pleroma), m.now.folderWarning)
        m.answerFolderWarning(false)
        assertEquals(post, m.now.folder)
        assertTrue(m.now.folderWarning.isEmpty())
        m.chooseFolder(pleroma)
        m.answerFolderWarning(true)
        runCurrent()
        assertEquals(pleroma, m.now.folder)
        assertTrue(m.now.folderWarning.isEmpty())

        m.chooseFolder(post)
        runCurrent()
        current = current.copy(children = listOf(child.copy(tip = child.pin)))
        m.reloadFolders()
        runCurrent()
        m.chooseFolder(pleroma)
        runCurrent()
        assertEquals(pleroma, m.now.folder)
        assertTrue(m.now.folderWarning.isEmpty())
    }

    @Test fun languageShownWithoutChoicesMarksTheChip() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = vm(fake, site = site(folderChanged { it.copy(languages = emptyList()) }))
        type(m.text, rain)
        checked()
        assertTrue(m.now.languageShown)
        assertEquals(emptyList<String>(), m.now.languages)
        assertNull(m.now.language)
        assertEquals(mapOf(ComposerField.Language to FieldError.Required), m.now.errors)
        assertFalse(m.now.fieldsOpen)
        assertFalse(m.now.canSend)
    }

    @Test fun badTitleLimitDoesNotCrash() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.sendAnswer = { _, _ -> SendOutcome.Refused(listOf(Problem.BadTitleLimit)) }
        val m = vm(fake, site = site(folderChanged { it.copy(titleLimit = 2) }))
        type(m.text, rain)
        checked()
        assertTrue(m.now.loaded)
        assertEquals("", m.now.autoTitle)
        assertEquals("", m.now.autoDescription)
        assertNull(m.now.titleLimit)
        assertEquals(emptyMap<ComposerField, FieldError>(), m.now.errors)
        assertTrue(m.now.canSend)
        m.send()
        runCurrent()
        assertEquals(ComposerMessage.CannotSendHere, m.now.message)

        // A folder that is gone gives empty automatic values too.
        val gone = vm(fake, site = site(workedExample.copy(folders = workedExample.folders.filter { it.path != post })))
        type(gone.text, rain)
        checked()
        assertFalse(gone.now.folderKnown)
        assertEquals(Pair("", ""), gone.now.autoTitle to gone.now.autoDescription)
    }

    @Test fun blankBodyMarksNothing() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = vm(fake)
        type(m.text, "#bridge #rain")
        type(m.title, "x".repeat(80))
        checked()
        assertEquals(emptyMap<ComposerField, FieldError>(), m.now.errors)
        assertFalse(m.now.canSend)
        assertFalse(m.now.fieldsOpen)
        type(m.text, "Rain.\n\n#bridge #rain")
        checked()
        assertEquals(mapOf(ComposerField.Title to FieldError.TitleTooLong(60, 80)), m.now.errors)
        assertTrue(m.now.fieldsOpen)
        assertFalse(m.now.canSend)
        m.toggleFields()
        assertTrue(m.now.fieldsOpen)            // a marked block cannot be closed
        type(m.text, "")
        checked()
        assertEquals(emptyMap<ComposerField, FieldError>(), m.now.errors)
        assertFalse(m.now.canSend)
        assertEquals("", m.now.autoTitle)
    }

    @Test fun validationBelongsToItsRevision() = composerTest {
        val fake = FakeOutbox { currentTime }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(fake, io = io)
        type(m.text, rain)
        assertFalse(m.now.canSend)              // not checked yet
        checked()
        assertTrue(m.now.canSend)
        assertEquals("Rain over the old bridge", m.now.autoTitle)
        type(m.text, "$rain More")
        assertFalse(m.now.canSend)              // the check belongs to the revision before
        checked()
        assertTrue(m.now.canSend)

        io.hold()
        type(m.title, "x".repeat(80))
        checked()                               // its check is in flight
        type(m.title, "Short")
        io.release()
        runCurrent()
        assertEquals(emptyMap<ComposerField, FieldError>(), m.now.errors)
        assertFalse(m.now.canSend)
        checked()
        assertEquals(emptyMap<ComposerField, FieldError>(), m.now.errors)
        assertTrue(m.now.canSend)
    }

    @Test fun suggestionBecomesARevision() = composerTest {
        val fake = FakeOutbox { currentTime }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(fake, io = io, usedTags = listOf("rain", "bridge", "rain", "river", "sea"))
        typeAtEnd(m.text, "$rain\n\n#bridge ")
        m.text.edit { selection = TextRange(3) }
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(0, usedReads)               // read only while the cursor ends a tag
        typeAtEnd(m.text, "$rain\n\n#bridge #r")
        assertEquals(listOf("rain", "river"), m.now.suggestions)
        assertTrue(usedReads > 0)
        checked()
        assertTrue(m.now.canSend)

        m.takeSuggestion("rain")
        val tagged = "$rain\n\n#bridge #rain "
        assertEquals(tagged, m.text.text.toString())
        assertEquals(TextRange(tagged.length), m.text.selection)
        assertEquals(emptyList<String>(), m.now.suggestions)
        assertFalse(m.now.canSend)              // a new revision waits for its own check
        checked()
        assertTrue(m.now.canSend)
        assertEquals("Rain over the old bridge", m.now.autoTitle)

        // A suggestion the cursor no longer ends is not taken, and makes no revision.
        m.takeSuggestion("river")
        assertEquals(tagged, m.text.text.toString())
        assertTrue(m.now.canSend)
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(listOf(Triple(0L, null, "$rain\n\n#bridge "), Triple(3_000L, "d1", tagged)),
            fake.saves.map { Triple(it.at, it.id, it.draft!!.text) })

        // A chip offered for "#r" does not land on another token the cursor moved to.
        typeAtEnd(m.text, "$tagged#s #r")
        assertEquals(listOf("river"), m.now.suggestions)
        m.text.edit { selection = TextRange(tagged.length + 2) }
        m.takeSuggestion("river")
        assertEquals("$tagged#s #r", m.text.text.toString())
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(listOf("sea"), m.now.suggestions)

        // The cursor moved off the tags: no suggestions, nothing to take.
        m.text.edit { selection = TextRange(3) }
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(emptyList<String>(), m.now.suggestions)
        val readsBefore = usedReads
        m.takeSuggestion("river")
        assertEquals("$tagged#s #r", m.text.text.toString())
        assertEquals(readsBefore, usedReads)     // a tap that cannot apply does not read the used tags

        m.text.edit { selection = TextRange(length) }
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(listOf("river"), m.now.suggestions)
        checked()
        io.hold()
        m.send()
        runCurrent()
        assertEquals(Busy.Sending, m.now.busy)
        assertEquals(emptyList<String>(), m.now.suggestions)
        m.takeSuggestion("river")               // the token is still actionable, but the editor is frozen
        assertEquals("$tagged#s #r", m.text.text.toString())
        io.release()
        runCurrent()
        assertEquals(PostDraft("$tagged#s #r", post, language = "en"), fake.sends.single().draft)
        assertTrue(m.now.closed)
    }

    @Test fun takingAnExactMatchCompletesTheToken() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = vm(fake, usedTags = listOf("rain", "rainbow"))
        val text = "Today #rain now"
        typeAtEnd(m.text, text)
        m.text.edit { selection = TextRange(11) }
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(listOf("rain", "rainbow"), m.now.suggestions)
        checked()
        assertTrue(m.now.canSend)

        m.takeSuggestion("rain")
        assertEquals(text, m.text.text.toString())
        assertEquals(TextRange(12), m.text.selection)             // behind the space that follows
        assertEquals(emptyList<String>(), m.now.suggestions)
        assertTrue(m.now.canSend)                                 // a selection change only: no new revision
        Snapshot.sendApplyNotifications()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(emptyList<String>(), m.now.suggestions)
        assertTrue(m.now.canSend)
        assertEquals(listOf(text), fake.saves.map { it.draft!!.text })
    }

    @Test fun aSuggestionIsNotTakenWhileFrozen() = composerTest {
        val tagging = "$rain\n\n#r"
        val fake = FakeOutbox { currentTime }
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }

        // Not loaded: the site read is held, so the gate is shut; the text is set past it to hold a tag being typed.
        val io = TestIo(StandardTestDispatcher(testScheduler))
        io.hold()
        val waiting = vm(fake, io = io, usedTags = listOf("rain"))
        assertFalse(waiting.now.loaded)
        waiting.text.setTextAndPlaceCursorAtEnd(tagging)
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(emptyList<String>(), waiting.now.suggestions)
        waiting.takeSuggestion("rain")
        assertEquals(tagging, waiting.text.text.toString())
        assertEquals(0, usedReads)
        waiting.text.setTextAndPlaceCursorAtEnd("")
        io.release()
        runCurrent()
        assertTrue(waiting.now.loaded)

        // Busy: Send runs.
        val sendIo = TestIo(StandardTestDispatcher(testScheduler))
        val sending = vm(fake, io = sendIo, usedTags = listOf("rain"))
        typeAtEnd(sending.text, tagging)
        assertEquals(listOf("rain"), sending.now.suggestions)
        checked()
        sendIo.hold()
        sending.send()
        runCurrent()
        assertEquals(Busy.Sending, sending.now.busy)
        assertEquals(emptyList<String>(), sending.now.suggestions)
        sending.takeSuggestion("rain")
        assertEquals(tagging, sending.text.text.toString())
        sendIo.release()
        runCurrent()

        // The author dialog is shown.
        assertTrue(sending.now.author != null)
        assertNull(sending.now.busy)
        assertEquals(emptyList<String>(), sending.now.suggestions)
        sending.takeSuggestion("rain")
        assertEquals(tagging, sending.text.text.toString())
        assertEquals(PostDraft(tagging, post, language = "en"), fake.sends.single().draft)
        sending.dismissAuthor()
        runCurrent()
        assertEquals(listOf("rain"), sending.now.suggestions)    // editable again: the same token is offered

        // Closed: the post is queued; a tap on the token that was actionable changes nothing.
        fake.sendAnswer = { id, _ -> SendOutcome.Queued(id, "src/content/post/p.md") }
        sending.send()
        runCurrent()
        assertTrue(sending.now.closed)
        assertEquals(emptyList<String>(), sending.now.suggestions)
        val reads = usedReads
        sending.takeSuggestion("rain")
        assertEquals(tagging, sending.text.text.toString())
        assertEquals(TextRange(tagging.length), sending.text.selection)
        assertEquals(reads, usedReads)
    }

    /**
     * The suggestions follow the editable state too: a cursor move whose notification arrives while the editor is
     * frozen shows its chips as soon as editing resumes, with no further edit or cursor move, and the used tags are
     * not read while frozen.
     */
    @Test fun suggestionsReturnWhenTheEditorCanBeEditedAgain() = composerTest {
        val tagging = "$rain\n\n#r"
        val fake = FakeOutbox { currentTime }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(fake, io = io, usedTags = listOf("rain"))
        typeAtEnd(m.text, tagging)
        m.text.edit { selection = TextRange(3) }
        Snapshot.sendApplyNotifications()
        runCurrent()
        checked()
        assertEquals(emptyList<String>(), m.now.suggestions)

        // The author dialog: the cursor reaches the end of "#r", Send is tapped before the notification is delivered.
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        m.text.edit { selection = TextRange(length) }
        m.send()
        runCurrent()
        assertTrue(m.now.author != null)
        var reads = usedReads
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(emptyList<String>(), m.now.suggestions)
        assertEquals(reads, usedReads)                         // frozen: not read
        m.dismissAuthor()
        assertEquals(listOf("rain"), m.now.suggestions)

        // The end of busy: a Send that is refused.
        m.text.edit { selection = TextRange(3) }
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(emptyList<String>(), m.now.suggestions)
        fake.sendAnswer = { _, _ -> SendOutcome.Refused(listOf(Problem.UnknownFolder)) }
        m.text.edit { selection = TextRange(length) }
        io.hold()
        m.send()
        runCurrent()
        assertEquals(Busy.Sending, m.now.busy)
        reads = usedReads
        Snapshot.sendApplyNotifications()
        runCurrent()
        assertEquals(emptyList<String>(), m.now.suggestions)
        assertEquals(reads, usedReads)
        io.release()
        runCurrent()
        assertNull(m.now.busy)
        assertEquals(ComposerMessage.CannotSendHere, m.now.message)
        assertEquals(listOf("rain"), m.now.suggestions)

        // The end of the load: a stored draft whose cursor ends a hashtag.
        fake.drafts["d7"] = PostDraft(tagging, post, language = "en")
        val stored = vm(fake, id = "d7", usedTags = listOf("rain"))
        assertTrue(stored.now.loaded)
        assertEquals(TextRange(tagging.length), stored.text.selection)
        assertEquals(listOf("rain"), stored.now.suggestions)
    }

    @Test fun recreationKeepsTheEditorAndId() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.drafts["d7"] = PostDraft("Rain", post, language = "en")
        val store = ViewModelStore()
        val first = vm(fake, id = "d7", store = store)
        assertEquals("Rain", first.text.text.toString())
        type(first.text, "Rain over the bridge")
        val second = vm(fake, id = "d7", store = store)
        assertSame(first, second)
        assertEquals("Rain over the bridge", second.text.text.toString())
        advanceTimeBy(3_000)
        type(second.text, "Rain over the old bridge")
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(1, fake.calls.count { it.kind == "draft" })
        assertEquals(1, siteCalls)
        assertEquals(listOf("d7"), fake.saves.map { it.id })       // one tick, with the newest text
        assertEquals(mapOf("d7" to PostDraft("Rain over the old bridge", post, language = "en")), fake.drafts)

        val fresh = ViewModelStore()
        val made = vm(fake, store = fresh)
        type(made.text, "New")
        assertSame(made, vm(fake, store = fresh))
        advanceTimeBy(3_000)
        type(made.text, "New post")
        assertEquals(listOf(null, "d1"), fake.saves.drop(1).map { it.id })
    }

    // Fix round 1.

    @Test fun theFieldsAreTheTruth() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = vm(fake)
        type(m.text, "Rain")                      // the collector has seen "Rain"; saved at once
        input(m.text, "Rain over the bridge")     // no notification from here on
        m.chooseLanguage("pl")                    // a chooser that reads the fields
        input(m.text, "Rain")                     // back to what the collector saw last
        advanceTimeBy(SAVE_INTERVAL_MS)
        runCurrent()
        assertEquals(PostDraft("Rain", post, language = "pl"), fake.saves.last().draft)
        assertEquals(PostDraft("Rain", post, language = "pl"), fake.drafts.getValue("d1"))

        // Close reads the fields too.
        input(m.text, "Rain at night")
        m.close()
        runCurrent()
        assertTrue(m.now.closed)
        assertEquals(PostDraft("Rain at night", post, language = "pl"), fake.drafts.getValue("d1"))
    }

    @Test fun authorSendsOnlyItsOwnSnapshot() = composerTest {
        val queued: (String, PostDraft) -> SendOutcome = { id, _ -> SendOutcome.Queued(id, "src/content/post/rain.md") }
        val sent = PostDraft(rain, post, language = "en")

        // A late edit while the dialog is shown: the author is stored, the dialog closes, nothing is sent.
        val late = FakeOutbox { currentTime }
        late.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        val m = written(late)
        m.send()
        runCurrent()
        assertTrue(m.now.author != null)
        m.text.setTextAndPlaceCursorAtEnd("$rain Late.")      // past the gate, as a late edit would be
        late.sendAnswer = queued
        m.saveAuthorAndSend("Ola Nowak", "ola@example.org")
        runCurrent()
        checked()
        assertEquals(listOf(ola), authors)
        assertNull(m.now.author)
        assertNull(m.now.busy)
        assertFalse(m.now.closed)
        assertEquals(0, cures)
        assertEquals(listOf(sent), late.sends.map { it.draft })

        // Unchanged fields: that snapshot is sent once.
        val same = FakeOutbox { currentTime }
        same.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        val n = written(same)
        n.send()
        runCurrent()
        same.sendAnswer = queued
        n.saveAuthorAndSend("Ola Nowak", "ola@example.org")
        runCurrent()
        assertEquals(1, cures)
        assertEquals(listOf(sent, sent), same.sends.map { it.draft })
        assertTrue(n.now.closed)

        // A Send tapped while the author write runs never goes out: not after a dismissal, not after a failed write.
        for (dismiss in listOf(true, false)) {
            val f = FakeOutbox { currentTime }
            f.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
            authorAnswer = dismiss
            val io = TestIo(StandardTestDispatcher(testScheduler))
            val k = vm(f, io = io)
            type(k.text, rain)
            checked()
            k.send()
            runCurrent()
            f.sendAnswer = queued
            settingsIo.hold()
            k.saveAuthorAndSend("Ola Nowak", "ola@example.org")
            runCurrent()
            k.send()
            runCurrent()
            if (dismiss) {
                k.dismissAuthor()
                runCurrent()
                k.send()
                runCurrent()
            }
            settingsIo.release()
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals("dismiss=$dismiss", 1, f.sends.size)
            assertFalse(k.now.closed)
            if (!dismiss) assertEquals(true, k.now.author?.failed)
        }
        authorAnswer = true
    }

    @Test fun clearedWhileTheFirstSaveWasBlocked() = composerTest {
        val env = real()
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(env.actions.asComposerOutbox(), io = io, site = env.site)
        io.hold()
        type(m.text, rain)                         // the first save waits
        type(m.text, "")
        advanceTimeBy(SAVE_INTERVAL_MS)
        runCurrent()
        io.release()
        runCurrent()
        advanceTimeBy(SAVE_INTERVAL_MS)             // within one tick of the answer, without any request
        runCurrent()
        val cleared = PostDraft("", post, language = "en")
        assertEquals(cleared, env.actions.items.value.single().draft)
        assertEquals(cleared, Outbox(env.dir) { 0L }.items.value.single().draft)
        m.close()
        runCurrent()
        assertTrue(m.now.closed)
        assertEquals(emptyList<String>(), records(env.dir))
    }

    @Test fun queuedCloseDoesNotWriteAfterAFailedFirstSave() = composerTest {
        val fake = FakeOutbox { currentTime }
        var failing = 1
        fake.failSave = { failing-- > 0 }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(fake, io = io)
        io.holdNext()
        type(m.text, "Hello")
        m.close()
        runCurrent()
        io.release()
        runCurrent()
        assertEquals(1, fake.saves.size)
        assertFalse(m.now.closed)
        assertNull(m.now.busy)
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        advanceTimeBy(10_000)
        m.onBackground()
        runCurrent()
        assertEquals(1, fake.saves.size)

        // A new tap on Close is explicit and writes.
        m.close()
        runCurrent()
        assertTrue(m.now.closed)
        assertEquals(listOf(null, null), fake.saves.map { it.id })
        assertEquals(setOf("d1"), fake.drafts.keys)
    }

    @Test fun queuedSendDoesNotWriteAfterAFailedFirstSave() = composerTest {
        val fake = FakeOutbox { currentTime }
        var failing = 1
        fake.failSave = { failing-- > 0 }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(fake, io = io)
        io.holdNext()
        type(m.text, rain)                         // the first save waits; its check does not
        checked()
        assertTrue(m.now.canSend)
        m.send()
        runCurrent()
        io.release()
        runCurrent()
        assertEquals(1, fake.saves.size)
        assertEquals(emptyList<FakeOutbox.Call>(), fake.sends)
        assertNull(m.now.busy)
        assertFalse(m.now.closed)
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, fake.saves.size)

        // A new tap on Send is explicit and writes.
        m.send()
        runCurrent()
        assertTrue(m.now.closed)
        assertEquals(listOf(null, null), fake.saves.map { it.id })
        assertEquals(listOf("d1"), fake.sends.map { it.id })
    }

    @Test fun closeKeepsTheEditorWhenDiscardFails() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = vm(fake)
        type(m.text, "Hello")
        advanceTimeBy(1_000)
        type(m.text, "")
        fake.failDiscard = true
        m.close()
        runCurrent()
        assertFalse(m.now.closed)
        assertNull(m.now.busy)
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        assertTrue("d1" in fake.drafts)
        fake.failDiscard = false
        m.retrySave()
        runCurrent()
        assertTrue(m.now.closed)
        assertEquals(emptyMap<String, PostDraft>(), fake.drafts)
        assertEquals(listOf("save", "discard", "save", "discard"), fake.calls.map { it.kind })
    }

    @Test fun acceptedWritesFinishAfterTheViewModelIsCleared() = composerTest {
        val env = real()
        val store = ViewModelStore()
        val m = vm(env.actions.asComposerOutbox(), site = env.site, store = store)
        type(m.text, "One")                        // saved at once
        advanceTimeBy(1_000)
        type(m.text, "One two")                    // waits for the interval
        store.clear()
        runCurrent()
        assertEquals(PostDraft("One two", post, language = "en"), env.actions.items.value.single().draft)

        // A write dispatched but not started when the store is cleared still completes, and the newest edit follows.
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val again = ViewModelStore()
        val n = vm(env.actions.asComposerOutbox(), io = io, site = env.site, store = again)
        io.hold()
        type(n.text, "Three")
        input(n.text, "Three four")
        again.clear()
        runCurrent()
        io.release()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf("One two", "Three four"), env.actions.items.value.map { it.draft.text })
        assertEquals(2, records(env.dir).size)
    }

    @Test fun typingDoesNotWaitForTheAuthorWrite() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(fake, io = io)
        type(m.text, rain)
        checked()
        m.send()
        runCurrent()
        settingsIo.hold()
        m.saveAuthorAndSend("Ola Nowak", "ola@example.org")
        runCurrent()                               // the author write waits
        m.dismissAuthor()
        advanceTimeBy(SAVE_INTERVAL_MS)
        type(m.text, "$rain Later.")
        runCurrent()
        assertEquals(PostDraft("$rain Later.", post, language = "en"), fake.saves.last().draft)
        m.close()
        runCurrent()
        assertTrue(m.now.closed)
        settingsIo.release()
        runCurrent()
        assertEquals(listOf(ola), authors)
        assertEquals(1, fake.sends.size)
        assertEquals(0, cures)
    }

    /** At the NoAuthor dialog: the post is written, checked and sent once, and the author was asked for. */
    private fun TestScope.askedForTheAuthor(
        fake: FakeOutbox,
        io: TestIo,
        store: ViewModelStore = ViewModelStore(),
    ): ComposerViewModel {
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        val m = vm(fake, io = io, store = store)
        type(m.text, rain)
        checked()
        m.send()
        runCurrent()
        assertTrue(m.now.author != null)
        return m
    }

    /**
     * The author joins the application's settings queue in the Save handler, at the tap: an older save from the
     * composer, whose write is still held, lands before a newer one from Settings, so the newer identity is the one
     * kept. Nothing the composer runs on io has run yet when Settings saves.
     */
    @Test fun anOlderComposerSaveLandsBeforeANewerSettingsSave() = composerTest {
        val folder = File(tmp.root, "site-on-disk")
        disk = SiteStore(folder).also { assertTrue(it.save(site(author = null))) }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = askedForTheAuthor(FakeOutbox { currentTime }, io)
        io.hold()
        settingsIo.hold()
        m.saveAuthorAndSend("Ola Nowak", "ola@example.org")
        val newer = Identity("Ola Kowalska", "ola.kowalska@example.org")
        settings.submit {
            authors += newer
            checkNotNull(disk).update { it.copy(author = newer) }
        }
        settingsIo.release()
        runCurrent()
        io.release()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf(ola, newer), authors)
        // What a new reader of the site finds on disk: the newer identity.
        assertEquals(newer, SiteStore(folder).load()?.author)
    }

    /** A save whose dialog is dismissed right after Save, and whose composer closes before its io ran, still lands. */
    @Test fun aSaveDismissedRightAfterTheTapStillLands() = composerTest {
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val fake = FakeOutbox { currentTime }
        val m = askedForTheAuthor(fake, io, store)
        io.hold()
        m.saveAuthorAndSend("Ola Nowak", "ola@example.org")
        m.dismissAuthor()
        store.clear()
        io.release()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf(ola), authors)
        assertEquals(0, cures)
        assertEquals(1, fake.sends.size)
    }

    @Test fun theGateRefusesInputWhileFrozen() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.drafts["d7"] = PostDraft("Rain", post, language = "en")
        fake.sendAnswer = { _, _ -> SendOutcome.WriteFailed }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        io.hold()
        val m = vm(fake, id = "d7", io = io)       // the stored draft is not loaded yet
        input(m.text, "Typed too early")
        assertEquals("", m.text.text.toString())
        io.release()
        runCurrent()
        assertEquals("Rain", m.text.text.toString())

        // While busy.
        input(m.text, rain)
        m.onBackground()
        runCurrent()
        checked()
        assertTrue(m.now.canSend)
        io.hold()
        m.send()
        runCurrent()
        assertEquals(Busy.Sending, m.now.busy)
        input(m.text, "Changed while sending")
        input(m.title, "A title")
        assertEquals(rain, m.text.text.toString())
        assertEquals("", m.title.text.toString())
        io.release()
        runCurrent()
        assertNull(m.now.busy)
        input(m.text, "$rain Accepted.")            // after a failed Send an edit is accepted
        assertEquals("$rain Accepted.", m.text.text.toString())

        // While the author dialog is shown.
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        m.onBackground()
        runCurrent()
        checked()
        m.send()
        runCurrent()
        assertTrue(m.now.author != null)
        input(m.description, "Late")
        input(m.text, "Late")
        assertEquals("", m.description.text.toString())
        assertEquals("$rain Accepted.", m.text.text.toString())
        m.dismissAuthor()
        input(m.text, "Open again")
        assertEquals("Open again", m.text.text.toString())
    }

    @Test fun retryAfterAnEditOnlySaves() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = written(fake)
        fake.failSave = { true }
        m.send()
        runCurrent()
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        fake.failSave = { false }
        type(m.text, "$rain Edited.")
        checked()
        m.retrySave()
        runCurrent()
        assertEquals(PostDraft("$rain Edited.", post, language = "en"), fake.drafts.getValue("d1"))
        assertEquals(emptyList<FakeOutbox.Call>(), fake.sends)
        assertFalse(m.now.closed)
        assertNull(m.now.busy)
        assertNull(m.now.message)
    }

    @Test fun retryOfAnUnchangedSendSendsOnce() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = written(fake)
        fake.failSave = { true }
        m.send()
        runCurrent()
        fake.failSave = { false }
        m.retrySave()
        m.retrySave()
        runCurrent()
        m.retrySave()
        runCurrent()
        assertTrue(m.now.closed)
        assertEquals(listOf(PostDraft(rain, post, language = "en")), fake.sends.map { it.draft })
    }

    @Test fun saveFailedStaysUntilASaveSucceeds() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.failSave = { true }
        val m = vm(fake)
        type(m.text, "Hello")
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        m.messageShown(m.now.messageId)
        runCurrent()
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        fake.failSave = { false }
        m.retrySave()
        runCurrent()
        assertNull(m.now.message)
        m.messageShown(m.now.messageId)
        assertNull(m.now.message)
    }

    @Test fun unknownIdClosesWithoutWriting() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = vm(fake, id = "d9")
        assertTrue(m.now.closed)
        m.text.setTextAndPlaceCursorAtEnd("Hello")
        m.onBackground()
        m.close()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf("draft"), fake.calls.map { it.kind })
    }

    /**
     * Task 10c, fix round 3: the message slot's id names the presentation. It stays while the same message is set again,
     * changes when a different message replaces it or an emptied slot is filled, and an acknowledgement clears the
     * message only for the id that is current.
     */
    @Test fun messageIdNamesThePresentation() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.drafts["d7"] = PostDraft(rain, post, language = "de")     // a language the folder no longer offers
        val m = vm(fake, id = "d7")
        checked()
        m.send()
        runCurrent()
        assertEquals(ComposerMessage.CannotSendHere, m.now.message)
        val first = m.now.messageId
        // The same message set again while it is pending keeps its id.
        m.send()
        runCurrent()
        assertEquals(ComposerMessage.CannotSendHere, m.now.message)
        assertEquals(first, m.now.messageId)
        // An acknowledgement for another presentation clears nothing.
        m.messageShown(first - 1)
        runCurrent()
        assertEquals(ComposerMessage.CannotSendHere, m.now.message)
        m.messageShown(first)
        runCurrent()
        assertNull(m.now.message)
        assertEquals("emptying the slot does not move its id", first, m.now.messageId)
        // The same message filling the emptied slot is a new presentation; the old id clears nothing now.
        m.send()
        runCurrent()
        assertEquals(ComposerMessage.CannotSendHere, m.now.message)
        val second = m.now.messageId
        assertNotEquals(first, second)
        m.messageShown(first)
        runCurrent()
        assertEquals(ComposerMessage.CannotSendHere, m.now.message)
        // A different message replacing it gets its own id too.
        m.chooseLanguage("pl")
        checked()
        fake.sendAnswer = { _, _ -> SendOutcome.NoFreeName }
        m.send()
        runCurrent()
        assertEquals(ComposerMessage.NoFreeName, m.now.message)
        assertNotEquals(second, m.now.messageId)
        m.messageShown(second)
        runCurrent()
        assertEquals(ComposerMessage.NoFreeName, m.now.message)
    }

    @Test fun removedLanguageAloneCannotBeSent() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.drafts["d7"] = PostDraft(rain, post, language = "de")
        val m = vm(fake, id = "d7")
        checked()
        assertTrue(m.now.folderKnown)
        assertFalse(m.now.draft)
        assertTrue(m.now.languageShown)
        assertEquals("de", m.now.language)
        assertEquals(mapOf(ComposerField.Language to FieldError.Required), m.now.errors)
        assertFalse(m.now.canSend)
        m.send()
        runCurrent()
        assertEquals(ComposerMessage.CannotSendHere, m.now.message)
        assertEquals(listOf("draft"), fake.calls.map { it.kind })
        m.chooseLanguage("pl")
        checked()
        assertEquals(emptyMap<ComposerField, FieldError>(), m.now.errors)
        assertTrue(m.now.canSend)
    }

    // Fix round 2.

    @Test fun reopenedDraftEditedBeforeTheObserverSawIt() = composerTest {
        val env = real()
        val id = env.actions.saveDraft(null, PostDraft(rain, post, language = "en"))!!
        val io = TestIo(StandardTestDispatcher(testScheduler))
        io.hold()
        val m = vm(env.actions.asComposerOutbox(), id = id, io = io, site = env.site)   // the collector saw empty fields
        assertFalse(m.now.loaded)
        io.release()
        runCurrent()
        assertEquals(rain, m.text.text.toString())
        input(m.text, "")                          // before any notification
        advanceTimeBy(SAVE_INTERVAL_MS)
        runCurrent()
        assertEquals(PostDraft("", post, language = "en"), Outbox(env.dir) { 0L }.items.value.single().draft)
    }

    @Test fun noInputBeforeANewDraftIsReady() = composerTest {
        val fake = FakeOutbox { currentTime }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        io.hold()
        val m = vm(fake, io = io)                  // the site is still loading
        input(m.text, "Too early")
        assertEquals("", m.text.text.toString())
        io.release()
        runCurrent()
        assertTrue(m.now.loaded)
        input(m.text, "Rain")
        assertEquals("Rain", m.text.text.toString())
        advanceTimeBy(SAVE_INTERVAL_MS)
        runCurrent()
        assertEquals(listOf(PostDraft("Rain", post, language = "en")), fake.saves.map { it.draft })
    }

    @Test fun anOlderSessionsLastWriteComesFirst() = composerTest {
        val env = real()
        val outbox = env.actions.asComposerOutbox()
        val io = TestIo(StandardTestDispatcher(testScheduler))
        fun stored(id: String) = env.actions.items.value.single { it.id == id }.draft.text

        // The older session's final write is accepted and held when the newer one opens the same draft.
        val x = env.actions.saveDraft(null, PostDraft("A", post, language = "en"))!!
        val first = ViewModelStore()
        val one = vm(outbox, id = x, io = io, site = env.site, store = first)
        input(one.text, "B")
        io.hold()
        first.clear()
        runCurrent()
        val two = vm(outbox, id = x, io = io, site = env.site, store = ViewModelStore())
        assertFalse(two.now.loaded)
        io.release()
        runCurrent()
        assertEquals("B", two.text.text.toString())
        input(two.text, "C")
        two.close()
        runCurrent()
        assertTrue(two.now.closed)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("C", stored(x))

        // The older session still has a write in flight and its final write waits behind it.
        val y = env.actions.saveDraft(null, PostDraft("D", post, language = "en"))!!
        val third = ViewModelStore()
        val three = vm(outbox, id = y, io = io, site = env.site, store = third)
        io.hold()
        type(three.text, "E")
        advanceTimeBy(SAVE_INTERVAL_MS)
        runCurrent()                               // a write of E is in flight
        input(three.text, "F")
        third.clear()
        runCurrent()
        val four = vm(outbox, id = y, io = io, site = env.site, store = ViewModelStore())
        io.release()
        runCurrent()
        assertEquals("F", four.text.text.toString())
        assertEquals("F", stored(y))
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("F", stored(y))

        // A cleared session of another draft delays a load only until its writes are done; that load is unaffected.
        val z = env.actions.saveDraft(null, PostDraft("G", post, language = "en"))!!
        val w = env.actions.saveDraft(null, PostDraft("W", post, language = "en"))!!
        val fifth = ViewModelStore()
        val five = vm(outbox, id = z, io = io, site = env.site, store = fifth)
        input(five.text, "H")
        io.holdNext()                              // only the older writer's next call, not the other draft's load
        fifth.clear()
        runCurrent()                               // its final write of H is held
        val six = vm(outbox, id = w, io = io, site = env.site, store = ViewModelStore())
        assertFalse(six.now.loaded)                // it waits for the drain, though nothing holds its own call
        io.release()
        runCurrent()
        assertTrue(six.now.loaded)
        assertEquals("W", six.text.text.toString())
        assertEquals("H", stored(z))
        assertEquals("W", stored(w))
    }

    @Test fun retryIsOneJobAlsoWhenTheViewModelIsCleared() = composerTest {
        // Retry of a failed discard: its save waits, the view model is cleared, the discard still runs.
        val fake = FakeOutbox { currentTime }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val m = vm(fake, io = io, store = store)
        type(m.text, "Hello")                      // saved at once as d1
        advanceTimeBy(1_000)
        type(m.text, "")
        fake.failDiscard = true
        m.close()
        runCurrent()
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        fake.failDiscard = false
        io.hold()
        m.retrySave()
        runCurrent()
        store.clear()
        runCurrent()
        io.release()
        runCurrent()
        assertEquals(listOf("save", "discard", "save", "discard"), fake.calls.map { it.kind })
        assertEquals(emptyMap<String, PostDraft>(), fake.drafts)

        // Retry of a failed Send of a draft never saved: its save waits, the view model is cleared, it still sends once.
        val never = FakeOutbox { currentTime }
        never.failSave = { true }
        val io2 = TestIo(StandardTestDispatcher(testScheduler))
        val store2 = ViewModelStore()
        val n = vm(never, io = io2, store = store2)
        type(n.text, rain)                         // the first save fails
        checked()
        n.send()
        runCurrent()                               // so does the Send's save
        assertEquals(emptyList<FakeOutbox.Call>(), never.sends)
        never.failSave = { false }
        io2.hold()
        n.retrySave()
        runCurrent()
        store2.clear()
        runCurrent()
        io2.release()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf(PostDraft(rain, post, language = "en")), never.sends.map { it.draft })
        assertEquals(1, never.drafts.size)
    }

    @Test fun saveFailedStaysThroughANoOpRetry() = composerTest {
        // Retry of a failed Send whose revision was saved before: SaveFailed stays until the Send's write answers.
        val fake = FakeOutbox { currentTime }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val m = vm(fake, io = io)
        type(m.text, rain)
        checked()
        fake.failSave = { true }
        m.send()
        runCurrent()
        fake.failSave = { false }
        io.hold()
        m.retrySave()
        runCurrent()
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        io.release()
        runCurrent()
        assertTrue(m.now.closed)

        // A retry that finds nothing to write is not a recovery.
        val other = FakeOutbox { currentTime }
        val n = vm(other)
        type(n.text, "One")                        // saved at once as d1
        other.failSave = { true }
        type(n.text, "One two")
        advanceTimeBy(SAVE_INTERVAL_MS)
        runCurrent()                               // the tick's save fails
        assertEquals(ComposerMessage.SaveFailed, n.now.message)
        type(n.text, "One")                        // back to what the store holds
        other.failSave = { false }
        n.retrySave()
        runCurrent()
        assertEquals(ComposerMessage.SaveFailed, n.now.message)
        assertEquals(2, other.saves.size)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(2, other.saves.size)          // saving is still stopped
        type(n.text, "One three")
        n.retrySave()
        runCurrent()
        assertNull(n.now.message)
        assertEquals(PostDraft("One three", post, language = "en"), other.drafts.getValue("d1"))
    }

    @Test fun saveFailedIsNotHiddenByARefusal() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.drafts["d7"] = PostDraft(rain, post, language = "de")
        val m = vm(fake, id = "d7")
        fake.failSave = { true }
        type(m.text, "$rain Later.")
        advanceTimeBy(SAVE_INTERVAL_MS)
        runCurrent()                               // the tick's save fails
        checked()
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        assertEquals(mapOf(ComposerField.Language to FieldError.Required), m.now.errors)
        m.send()
        runCurrent()
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        m.messageShown(m.now.messageId)
        assertEquals(ComposerMessage.SaveFailed, m.now.message)
        assertEquals(emptyList<FakeOutbox.Call>(), fake.sends)
    }

    @Test fun aCleanBackgroundLeavesNoDebt() = composerTest {
        val fake = FakeOutbox { currentTime }
        val m = vm(fake)
        type(m.text, "One")                        // saved at once
        advanceTimeBy(1_000)
        m.onBackground()                           // nothing to save, decided now
        type(m.text, "One two")                    // back in the foreground, before anything else ran
        assertEquals(1, fake.saves.size)
        advanceTimeBy(SAVE_INTERVAL_MS - 1_000)
        runCurrent()
        assertEquals(listOf(0L, 3_000L), fake.saves.map { it.at })
        assertEquals("One two", fake.saves.last().draft!!.text)
    }

    @Test fun theTickerNeedsNoNotification() = composerTest {
        val env = real()
        val m = vm(env.actions.asComposerOutbox(), site = env.site)
        input(m.text, "Rain")                      // the first edit, never notified
        input(m.title, "Bridge")
        advanceTimeBy(SAVE_INTERVAL_MS)
        runCurrent()
        assertEquals(PostDraft("Rain", post, title = "Bridge", language = "en"), env.actions.items.value.single().draft)
        input(m.text, "Rain at night")
        advanceTimeBy(SAVE_INTERVAL_MS)
        runCurrent()
        assertEquals("Rain at night", Outbox(env.dir) { 0L }.items.value.single().draft.text)
    }

    // Fix round 3.

    @Test fun reopenPublishedFirstIdWaitsForFinalSave() = composerTest {
        val env = real()
        val main = HoldingMain(StandardTestDispatcher(testScheduler))
        Dispatchers.setMain(main)
        val actions = env.actions
        var armed = true
        // The first save is done and its id is in the store, but its answer has not reached the session yet.
        val outbox = object : ComposerOutbox by actions.asComposerOutbox() {
            override fun saveDraft(id: String?, draft: PostDraft): String? = actions.saveDraft(id, draft).also {
                if (armed && id == null) {
                    armed = false
                    main.holdNext()
                }
            }
        }
        val io = TestIo(StandardTestDispatcher(testScheduler))
        val first = ViewModelStore()
        val one = vm(outbox, io = io, site = env.site, store = first)
        type(one.text, "A")
        val x = actions.items.value.single().id
        assertEquals("A", actions.items.value.single().draft.text)
        input(one.text, "B")
        first.clear()
        runCurrent()
        val two = vm(actions.asComposerOutbox(), id = x, io = io, site = env.site, store = ViewModelStore())
        main.release()
        runCurrent()
        assertEquals("B", two.text.text.toString())
        input(two.title, "Bridge")
        two.close()
        runCurrent()
        assertTrue(two.now.closed)
        assertEquals(PostDraft("B", post, title = "Bridge", language = "en"), actions.items.value.single().draft)
        val onDisk = Outbox(env.dir) { 0L }.items.value.single().draft    // read back from the folder
        assertEquals(PostDraft("B", post, title = "Bridge", language = "en"), onDisk)
        assertEquals(1, records(env.dir).size)
    }

    @Test fun reopenWaitsForCloseAcceptedBeforeLoad() = composerTest {
        val env = real()
        val x = env.actions.saveDraft(null, PostDraft("", post, language = "en"))!!     // an existing blank draft
        val io = TestIo(StandardTestDispatcher(testScheduler))
        io.hold()
        val first = ViewModelStore()
        val one = vm(env.actions.asComposerOutbox(), id = x, io = io, site = env.site, store = first)   // its load waits
        one.close()
        first.clear()
        runCurrent()
        val two = vm(env.actions.asComposerOutbox(), id = x, io = io, site = env.site, store = ViewModelStore())
        io.release()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(two.now.closed)                 // X is gone: closed without writing
        assertFalse(two.now.loaded)
        assertTrue(env.actions.items.value.none { it.id == x })
        assertEquals(emptyList<String>(), records(env.dir))
    }

    @Test fun returningFromPhotosAfterProcessDeathKeepsTheTimeEvenIfItExpired() = composerTest {
        val due = OffsetDateTime.parse("2028-10-29T02:30:00+02:00")
        for (camera in listOf(true, false)) {
            val fake = FakeOutbox()
            val m = vm(fake, clock = { due.minusHours(1).toInstant() })
            type(m.text, rain)
            checked()
            m.chooseTime(due)
            m.preparePicker(camera)
            runCurrent()
            val request = requireNotNull(m.now.picker)
            val saved = androidx.lifecycle.SavedStateHandle()
            PhotoRequestState(saved).start(request, if (camera) "camera" else null)
            val restored = PhotoRequestState(androidx.lifecycle.SavedStateHandle(
                saved.keys().associateWith { saved.get<String>(it) }
            ))
            restored.receive(ok = false)
            assertEquals(due, restored.chosenTime)
            val editor = vm(fake, restored.draftId, clock = { due.toInstant() }, restoredTime = restored.chosenTime)
            restored.consume()
            assertNull(restored.chosenTime)
            checked()
            assertEquals(due, editor.now.dueAt)
            assertEquals(rain, editor.text.text.toString())
            editor.send()
            runCurrent()
            assertEquals(ComposerMessage.InvalidTime, editor.now.message)
            assertTrue(fake.sends.isEmpty())
            assertFalse(editor.now.closed)
        }
    }

    @Test fun scheduledChoiceSurvivesAuthorEntryAndCannotBeChangedWhileSending() = composerTest {
        val fake = FakeOutbox { currentTime }
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        val model = written(fake)
        val due = OffsetDateTime.now().plusHours(1)
        model.chooseTime(due)
        assertEquals(due, model.now.dueAt)
        assertTrue(fake.sends.isEmpty())
        model.send()
        model.chooseTime(null)
        runCurrent()
        assertTrue(model.now.author != null)
        model.chooseTime(due.plusDays(3))
        assertEquals(due, model.now.dueAt)
        fake.sendAnswer = { id, _ -> SendOutcome.Queued(id, "src/content/post/rain.md") }
        model.saveAuthorAndSend("Ola Nowak", "ola@example.org")
        runCurrent()
        assertTrue(model.now.closed)
        assertEquals(listOf(due, due), fake.times)
    }

    @Test fun scheduledTimeExpiringDuringAuthorEntryKeepsTheDraftAndDoesNotSendNow() = composerTest {
        val due = OffsetDateTime.parse("2028-03-26T14:00:00+02:00")
        var time = due.minusMinutes(2)
        val fake = FakeOutbox { currentTime }
        fake.sendAnswer = { _, _ -> SendOutcome.NoAuthor }
        val model = vm(fake, clock = { time.toInstant() })
        type(model.text, rain)
        checked()
        model.chooseTime(due)
        model.send()
        runCurrent()
        time = due.minusSeconds(59)
        model.saveAuthorAndSend("Ola Nowak", "ola@example.org")
        runCurrent()
        model.send()
        runCurrent()
        assertEquals(listOf(due), fake.times)
        assertEquals(due, model.now.dueAt)
        assertEquals(ComposerMessage.InvalidTime, model.now.message)
        assertNull(model.now.busy)
        assertFalse(model.now.closed)
        assertEquals(rain, model.text.text.toString())
        model.chooseTime(null)
        assertTrue(model.now.canSend)
    }

    @Test fun scheduledTimeIsRemovedForDraftsAndNeverOfferedOnAnUpdate() = composerTest {
        val due = OffsetDateTime.now().plusDays(2)
        val model = written(FakeOutbox(), site(withDraftRule))
        model.chooseTime(due)
        model.chooseDraft(true)
        assertTrue(model.now.draft)
        assertNull(model.now.dueAt)
        assertEquals(ComposerMessage.DraftTimeRemoved, model.now.message)
        model.chooseTime(due)
        model.chooseDraft(false)
        assertNull(model.now.dueAt)
        val existing = vm(real().existing())
        existing.chooseTime(due)
        assertNull(existing.now.dueAt)
    }

    @Test fun scheduledRetryOnlySendsIfTheSameTimeIsStillSelected() = composerTest {
        val due = OffsetDateTime.now().plusDays(1)
        for (remove in listOf(false, true)) {
            val fake = FakeOutbox()
            val m = written(fake)
            m.chooseTime(due)
            fake.failSave = { true }
            m.send()
            runCurrent()
            assertEquals(ComposerMessage.SaveFailed, m.now.message)
            fake.failSave = { false }
            if (remove) m.chooseTime(null)
            m.retrySave()
            runCurrent()
            assertEquals(if (remove) emptyList() else listOf(due), fake.times)
            assertEquals(!remove, m.now.closed)
        }
    }
}
