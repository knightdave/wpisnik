package pl.rycerz.wpisnik.ui.home

import java.io.File
import java.time.OffsetDateTime
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.FolderProblem
import pl.rycerz.wpisnik.outbox.FolderProgress
import pl.rycerz.wpisnik.outbox.OutboxItem
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.outbox.OutboxState.NeedsAttention
import pl.rycerz.wpisnik.outbox.OutboxState.Sending
import pl.rycerz.wpisnik.outbox.OutboxState.Unfinished
import pl.rycerz.wpisnik.outbox.OutboxState.Waiting
import pl.rycerz.wpisnik.outbox.Queued
import pl.rycerz.wpisnik.ui.parts.ChipKind

/** The rows of the card "On this phone" (E.3, Decisions 16 and 17), without any screen. */
class OnPhoneTest {
    private val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private val destination = Destination("git@git.example.org:ola/blog.git", "main")
    private val draft =
        PostDraft("Rain over the old bridge. The square was empty.\n\n#Bridge\n", "src/content/post", language = "en")
    private val now = 7L * 24 * 3600 * 1_000_000_000L
    private val noMismatch: (String, Int) -> Boolean = { _, _ -> false }
    private val mismatch: (String, Int) -> Boolean = { _, _ -> true }
    private var nextSeq = 1L

    private fun item(state: OutboxState, attempted: Boolean = false, draft: PostDraft = this.draft): OutboxItem {
        val seq = nextSeq++
        val id = "%016x".format(0x1000 + seq)
        val queued = if (state == Unfinished) null else Queued("Rain over the old bridge", "src/content/post/rain-$seq.md", time,
            "post: Rain over the old bridge", destination, attempted)
        return OutboxItem(id, seq, draft, queued, state)
    }

    @Test fun anInterruptedUpdateKeepsItsOwnWarningAndOnlySafeActions() {
        fun stopped(reason: Attention, child: String?, deleting: Boolean = false): OutboxItem {
            val current = item(NeedsAttention(reason), attempted = true)
            return current.copy(queued = current.queued!!.copy(deleting = deleting,
                folders = FolderProgress(listOf("writing", "pictures"), true, FolderProblem(child))))
        }
        for (cause in listOf(Attention.SignInRefused, Attention.NoFilter, Attention.KeyNotOnServer,
            Attention.KeyUnreadable, Attention.NotFound, Attention.ServerNotTrusted)) {
            assertEquals(cause.toString(), RowAction.CheckFolder, rows(stopped(cause, "writing")).single().action)
            assertEquals(cause.toString(), RowAction.Fix, rows(stopped(cause, null)).single().action)
        }
        assertEquals(RowAction.CheckFolder, rows(stopped(Attention.KeyChanged("git.example.org", 22), "pictures")).single().action)
        for (root in listOf(null, "pictures")) {
            val post = stopped(Attention.SignInRefused, root)
            val queued = post.queued!!
            val progress = queued.folders!!.copy(problem = FolderProblem(root, generation = "previous"), revision = Any())
            val items = listOf(post.copy(queued = queued.copy(folders = progress)))
            val repaired = onPhoneRows(items, true, null, noMismatch, now) { it.id == post.id && it.root == root }.single()
            assertEquals(RowAction.Retry, repaired.action)
            assertEquals(text(R.string.pair_retry), repaired.sentence)
            assertTrue(repaired.repair!!.revision === progress.revision)
            assertEquals(if (root == null) RowAction.Fix else RowAction.CheckFolder, rows(items.single()).single().action)
        }
        val refusal = Attention.PushRefused("Branch protected")
        val list = rows(stopped(refusal, null), stopped(refusal, "pictures", true), stopped(refusal, "writing"))
        for (row in list) {
            assertEquals(RowMenu.None, row.menu)
            assertEquals(RowTap.None, row.tap)
            assertEquals(RowAction.Retry, row.action)
            assertEquals("Branch protected", row.server)
            assertEquals(if (row.deleting) R.string.pair_delete_warning else R.string.pair_warning, row.warning)
        }
        assertEquals(listOf("pictures"), list[1].repositories.first().args)
        assertEquals(text(R.string.pair_folder_write), list[1].sentence)
        assertEquals(text(R.string.pair_site_write), list[2].sentence)
        val redirected = rows(stopped(Attention.Redirected("git.example.org"), "writing")).single()
        assertTrue(redirected.redirect)
        assertEquals(listOf("git.example.org"), redirected.sentence!!.args)
        val rule = stopped(Attention.DraftRuleChanged, null)
        val changed = rule.copy(queued = rule.queued!!.copy(
            folders = FolderProgress(listOf("writing"), false, FolderProblem(cause = FolderProblem.Cause.Files))))
        assertEquals(text(R.string.pair_destination), rows(changed).single().sentence)
        val asking = stopped(Attention.OtherDestination, null)
        val fresh = asking.copy(queued = asking.queued!!.copy(attempted = false,
            folders = FolderProgress(listOf("writing"), false, FolderProblem(cause = FolderProblem.Cause.Destination))))
        assertEquals(RowAction.CheckFolder, rows(fresh).single().action)
        val missing = FolderProblem("writing", FolderProblem.Cause.MissingBranch)
        for (attempted in listOf(false, true)) {
            val item = fresh.copy(queued = fresh.queued!!.copy(attempted = attempted,
                folders = FolderProgress(listOf("writing"), false, missing)))
            val held = rows(item).single()
            assertEquals(RowAction.CheckFolder, held.action)
            assertEquals(text(R.string.pair_missing_branch), held.sentence)
            assertEquals(if (attempted) RowMenu.None else RowMenu.EditDiscard, held.menu)
        }
        val otherSite = fresh.copy(queued = fresh.queued!!.copy(folders = FolderProgress(listOf("writing"), false)))
        assertEquals(RowAction.Edit, rows(otherSite).single().action)
        assertEquals(R.string.home_att_other_site, rows(otherSite).single().chipLabel)
        assertEquals(RowAction.Retry, rows(asking).single().action)
    }

    @Test fun scheduledRowsKeepTheirTimeOfflineAndNeverHideAnUncertainAttempt() {
        val future = time.plusYears(100)
        val waiting = item(Waiting(null))
        val blocked = waiting.copy(state = Waiting(null, behindFolder = true))
        val pending = rows(blocked).single()
        assertEquals(R.string.pair_waiting, pending.chipLabel)
        assertEquals(RowMenu.EditDiscard, pending.menu)
        val scheduled = blocked.copy(queued = waiting.queued!!.copy(dueAt = future))
        assertEquals(R.string.send_scheduled, rows(scheduled, online = false).single().chipLabel)
        val attempt = scheduled.copy(queued = scheduled.queued!!.copy(attempted = true))
        assertEquals(RowMenu.DiscardOnly, rows(attempt).single().menu)
        assertEquals(text(R.string.home_att_attempt_help), rows(attempt).single().sentence)
        val unsure = attempt.copy(state = NeedsAttention(Attention.Uncertain("posts/rain.md")))
        assertEquals(ChipKind.Failed, rows(unsure).single().chip)
    }

    private fun failed(reason: Attention, attempted: Boolean = false) = item(NeedsAttention(reason), attempted)

    private fun rows(vararg items: OutboxItem, online: Boolean = true, problem: HomeProblem? = null,
        hasMismatch: (String, Int) -> Boolean = mismatch, elapsedNow: Long = now) =
        onPhoneRows(items.toList(), online, problem, hasMismatch, elapsedNow)

    private fun text(id: Int, vararg args: String) = UiText(id, args.toList())

    /** One reason's row: its label, sentence, server words and action, for a first attempt and for an attempted item. */
    private class Case(
        val reason: Attention, val label: Int, val sentence: UiText?, val server: String?, val action: RowAction?,
        val attemptedSentence: UiText? = sentence, val attemptedAction: RowAction? = action,
    )

    private val attemptHelp = UiText(R.string.home_att_attempt_help)

    private val cases = listOf(
        Case(Attention.KeyNotOnServer, R.string.home_att_key_missing, text(R.string.setup_key_not_on_server), null,
            RowAction.Fix),
        Case(Attention.SignInRefused, R.string.home_sign_in_refused, null, null, RowAction.Fix),
        Case(Attention.ReadOnly, R.string.home_att_read_only, text(R.string.setup_read_only), null, RowAction.Fix),
        Case(Attention.KeyChanged("git.example.org", 22), R.string.home_key_changed, null, null, RowAction.Settings),
        Case(Attention.ServerNotTrusted, R.string.home_att_unknown_server, text(R.string.home_server_not_trusted), null,
            RowAction.Fix),
        Case(Attention.KeyUnreadable, R.string.home_att_key_unreadable, text(R.string.home_key_unreadable), null, RowAction.Fix),
        Case(Attention.NoAuthor, R.string.home_att_no_author, text(R.string.composer_author_help), null, RowAction.Author),
        Case(Attention.Redirected("blog.example.org"), R.string.home_att_redirected,
            text(R.string.home_redirected_host, "blog.example.org"), null, RowAction.Retry),
        Case(Attention.PushRefused("Posts are closed today"), R.string.home_server_refused, text(R.string.home_att_refused_help), "Posts are closed today",
            RowAction.Retry),
        Case(Attention.NotFound, R.string.home_att_not_found, text(R.string.setup_not_found), null, RowAction.Retry),
        Case(Attention.NoFilter, R.string.home_att_no_filter, text(R.string.setup_no_filter), null, RowAction.Fix),
        Case(Attention.Failed, R.string.home_att_failed, null, null, RowAction.Retry),
        Case(Attention.PhotoUpload(LfsProblem.Missing), R.string.home_lfs_missing,
            text(R.string.home_lfs_missing_help), null, null, attemptHelp, RowAction.Retry),
        Case(Attention.PhotoUpload(LfsProblem.Access), R.string.home_lfs_access,
            text(R.string.home_lfs_access_help), null, RowAction.Retry, attemptHelp),
        Case(Attention.PhotoUpload(LfsProblem.Trust), R.string.home_lfs_trust,
            text(R.string.home_lfs_trust_help), null, RowAction.Retry, attemptHelp),
        Case(Attention.PhotoUpload(LfsProblem.Invalid), R.string.home_lfs_invalid,
            text(R.string.home_lfs_invalid_help), null, RowAction.Retry, attemptHelp),
        Case(Attention.PhotoUpload(LfsProblem.Consent), R.string.home_lfs_consent,
            text(R.string.home_lfs_consent_help), null, RowAction.Retry, attemptHelp),
        Case(Attention.PhotoUpload(LfsProblem.LocalNetwork), R.string.home_lfs_local,
            text(R.string.home_lfs_local_help), null, RowAction.Retry, attemptHelp),
        Case(Attention.Stale("src/content/post/rain.md", "2".repeat(40)), R.string.home_att_name_taken, null,
            "src/content/post/rain.md", RowAction.Retry),
        Case(Attention.Stale("images/rain-1.webp", "3".repeat(40), photo = true), R.string.home_att_name_taken,
            text(R.string.home_att_photo_taken_help),
            "images/rain-1.webp", RowAction.Edit, attemptHelp, null),
        Case(Attention.Uncertain("src/content/post/rain.md"), R.string.home_att_uncertain, text(R.string.home_att_uncertain_help),
            null, RowAction.SendAgain),
        Case(Attention.OtherDestination, R.string.home_att_other_site, text(R.string.home_att_other_site_help), null, RowAction.Edit,
            attemptHelp, null),
        Case(Attention.DraftRuleChanged, R.string.home_att_draft_rule, text(R.string.home_att_resend_help), null, RowAction.Edit,
            attemptHelp, null),
        Case(Attention.NoFreeName, R.string.home_att_no_name, text(R.string.home_att_no_name_help), null, RowAction.Edit,
            attemptHelp, null),
        Case(Attention.Damaged, R.string.home_att_damaged, text(R.string.home_att_resend_help), null, RowAction.Edit,
            attemptHelp, null),
    )

    @Test fun editsAndDeletionsNeverSuggestDiscardJustBecauseTheOldPostExists() {
        for (state in listOf(Waiting(null), NeedsAttention(Attention.OtherDestination),
            NeedsAttention(Attention.Uncertain("posts/rain.md")))) {
            val new = item(state, attempted = true)
            val edit = new.copy(editing = true)
            val delete = edit.copy(queued = edit.queued!!.copy(deleting = true))
            val shown = rows(new, edit, delete)
            val messages = shown.map { requireNotNull(it.sentence).id }
            assertEquals(3, messages.distinct().size)
            val uncertain = state is NeedsAttention && state.reason is Attention.Uncertain
            assertEquals(if (uncertain) R.string.home_att_uncertain_update else R.string.home_att_attempt_update,
                rows(edit).single().sentence!!.id)
            assertEquals(if (uncertain) R.string.home_att_uncertain_delete else R.string.home_att_attempt_delete,
                rows(delete).single().sentence!!.id)
            assertTrue(shown.all { it.mayHaveLanded })
            assertTrue(shown.all { it.menu == RowMenu.DiscardOnly && it.phoneOnlyDiscard })
            if (state is NeedsAttention && state.reason is Attention.Uncertain) {
                assertTrue(shown.all { it.action == RowAction.SendAgain })
            }
            val copy = edit.copy(queued = edit.queued!!.copy(copying = true))
            val together = rows(new, edit, delete, copy)
            assertEquals(4, together.map { requireNotNull(it.sentence).id }.distinct().size)
            val copied = rows(copy).single()
            assertFalse(copied.editing)
            assertEquals(if (uncertain) R.string.home_att_uncertain_copy else R.string.home_att_attempt_copy,
                copied.sentence!!.id)
        }
    }

    @Test fun queuedDeletionHasItsOwnStatusAndCanOnlyBeCancelledLocally() {
        val waiting = item(Waiting(now + 1))
        val delete = waiting.copy(queued = waiting.queued!!.copy(deleting = true))
        val offline = rows(delete, online = false).single()
        assertEquals(R.string.home_waiting_delete, offline.chipLabel)
        val blocked = rows(delete.copy(state = Waiting(null, behindFolder = true))).single()
        assertTrue(blocked.deleting)
        assertEquals(R.string.pair_waiting_delete, blocked.chipLabel)
        assertEquals("Rain over the old bridge", offline.text)
        assertEquals(RowMenu.None, offline.menu)
        assertTrue(offline.phoneOnlyDiscard)
        assertEquals(R.string.home_deleting, rows(delete).single().chipLabel)
        assertEquals(R.string.home_deleting, rows(delete.copy(state = Sending)).single().chipLabel)
        val later = rows(delete.copy(state = Waiting(null)), online = false).single()
        assertEquals(RowTap.None, later.tap)
        assertEquals(RowMenu.DiscardOnly, later.menu)
        assertTrue(later.phoneOnlyDiscard)
    }

    @Test fun aChangedUpdateOffersChoicesBoundToTheConflictButNeverDeletesAReplacement() {
        val original = item(Waiting(null))
        val queue = original.queued!!
        val conflict = Attention.Stale(queue.path, "b".repeat(40), existing = true, actualMode = 0x81ed)
        fun shown(attention: Attention.Stale, delete: Boolean = false) =
            rows(original.copy(queued = queue.copy(deleting = delete), state = NeedsAttention(attention))).single()
        val row = shown(conflict)
        assertEquals(RowAction.Resolve, row.action)
        assertEquals(RowMenu.None, row.menu)
        assertEquals(RowTap.None, row.tap)
        assertTrue(row.canOverwrite)
        assertFalse(row.deleting)
        assertEquals(conflict, row.reason)
        for (invalid in listOf(conflict.copy(actualMode = 0xa000), conflict.copy(actualBlobId = null),
                conflict.copy(path = "images/photo.webp"))) assertFalse(shown(invalid).canOverwrite)
        val changedDelete = shown(conflict, delete = true)
        assertTrue(changedDelete.deleting)
        assertFalse(changedDelete.canOverwrite)
        assertEquals(RowAction.Resolve, changedDelete.action)
    }

    @Test fun photoConflictKeepsEachEditReachableWithoutOfferingOverwrite() {
        for (blob in listOf(null, "a".repeat(40))) {
            val cause = Attention.Stale("public/media/sail.webp", blob, existing = true, actualMode = blob?.let { 0x81a4 })
            val first = failed(cause).copy(editing = true)
            val second = failed(cause).copy(editing = true)
            val copy = failed(cause).let { it.copy(queued = it.queued!!.copy(copying = true), editing = true) }
            for (row in rows(first, second, copy)) {
                assertEquals(RowAction.Edit, row.action)
                assertEquals(RowMenu.EditDiscard, row.menu)
                assertEquals(RowTap.Edit, row.tap)
                assertEquals(cause.path, row.server)
                assertTrue(row.sentence != null)
                assertTrue(row.phoneOnlyDiscard)
                assertFalse(row.canOverwrite)
            }
            val marked = rows(failed(cause, attempted = true).copy(editing = true)).single()
            assertEquals(RowTap.None, marked.tap)
            assertEquals(RowMenu.DiscardOnly, marked.menu)
            assertFalse(marked.action == RowAction.Edit)
        }
    }

    private fun serialName(reason: Attention) =
        Json.encodeToJsonElement(Attention.serializer(), reason).jsonObject.getValue("type").jsonPrimitive.content

    @Test fun missingPhotoOfAPublishedPostCanBeSavedWithoutResending() {
        val path = "images/rain-1.webp"
        val reason = Attention.Stale(path, null, photo = true, missingFromPost = true)
        val row = rows(failed(reason)).single()
        assertEquals(R.string.home_att_photo_missing, row.chipLabel)
        assertEquals(text(R.string.home_att_photo_missing_help), row.sentence)
        assertEquals(path, row.server)
        assertEquals(RowTap.None, row.tap)
        assertEquals(RowMenu.DiscardOnly, row.menu)
        assertTrue(row.phoneOnlyDiscard)
        assertEquals(RowAction.SavePhoto, row.action)
    }

    @Test fun everyAttentionHasItsRow() {
        val every = Attention.serializer().descriptor.getElementDescriptor(1).elementNames.toSet()
        assertEquals(19, every.size)
        assertEquals(every, cases.map { serialName(it.reason) }.toSet())
        for (case in cases) for (attempted in listOf(false, true)) {
            val name = "${serialName(case.reason)}, attempted: $attempted"
            val item = failed(case.reason, attempted)
            val row = rows(item).single()
            assertEquals(name, item.id, row.id)
            assertEquals(name, ChipKind.Failed, row.chip)
            assertEquals(name, case.label, row.chipLabel)
            if (case.reason == Attention.ReadOnly) {
                val https = destination.copy(address = "https://git.example.org/ola/blog.git")
                val signedIn = rows(item.copy(queued = item.queued!!.copy(destination = https))).single()
                assertEquals(R.string.home_att_https_read_only, signedIn.chipLabel)
                assertEquals(text(R.string.setup_https_read_only), signedIn.sentence)
                assertEquals(RowAction.Fix, signedIn.action)
                // After a move the site can sign in another way than the address its posts were queued with.
                val moved = onPhoneRows(listOf(item), true, null, mismatch, now, address = https.address).single()
                assertEquals(R.string.home_att_https_read_only, moved.chipLabel)
            }
            // The row keeps the reason it was built from: Retry acts on the cause that was shown.
            assertEquals(name, case.reason, row.reason)
            assertEquals(name, if (attempted) case.attemptedSentence else case.sentence, row.sentence)
            assertEquals(name, case.server, row.server)
            assertEquals(name, if (attempted) case.attemptedAction else case.action, row.action)
            val locked = attempted || case.reason is Attention.Uncertain
            assertEquals(name, if (locked) RowTap.None else RowTap.Edit, row.tap)
            assertEquals(name, if (locked) RowMenu.DiscardOnly else RowMenu.EditDiscard, row.menu)
            assertEquals(name, locked, row.phoneOnlyDiscard)
            // Every red chip has a way out: its action, Edit, or Discard.
            assertTrue(name, row.action != null || row.tap == RowTap.Edit || row.menu != RowMenu.None)
        }
        // A redirect without a host says so without one.
        assertEquals(text(R.string.home_redirected), rows(failed(Attention.Redirected(null))).single().sentence)
    }

    @Test fun twoRedirectHostsAreTwoCauses() {
        val first = failed(Attention.Redirected("a.example.org"))
        val second = failed(Attention.Redirected("b.example.org"))
        val again = failed(Attention.Redirected("a.example.org"))
        val unnamed = failed(Attention.Redirected(null))
        val byId = rows(first, second, again, unnamed).associateBy { it.id }
        assertEquals(text(R.string.home_redirected_host, "a.example.org"), byId.getValue(again.id).sentence)
        assertEquals(RowAction.Retry, byId.getValue(again.id).action)
        assertEquals(text(R.string.home_redirected_host, "b.example.org"), byId.getValue(second.id).sentence)
        assertEquals(RowAction.Retry, byId.getValue(second.id).action)
        assertEquals(text(R.string.home_redirected), byId.getValue(unnamed.id).sentence)
        assertEquals(RowAction.Retry, byId.getValue(unnamed.id).action)
        // The older row of host a repeats its cause: chip alone, tap and menu kept.
        val repeated = byId.getValue(first.id)
        assertNull(repeated.sentence)
        assertNull(repeated.action)
        assertEquals(RowTap.Edit, repeated.tap)
        assertEquals(RowMenu.EditDiscard, repeated.menu)
    }

    /** Rows that are not stopped carry no reason. */
    @Test fun onlyStoppedRowsCarryAReason() {
        val shown = rows(item(Unfinished), item(Waiting(null)), item(Sending), failed(Attention.Failed))
        assertEquals(Attention.Failed, shown.single { it.chip == ChipKind.Failed }.reason)
        assertEquals(3, shown.count { it.chip != ChipKind.Failed && it.reason == null })
    }

    /** A refused push says what to do: the sentence, the server's words under it, and Retry; a repeat shows the chip alone. */
    @Test fun aRefusedPushSaysWhatToDo() {
        val older = failed(Attention.PushRefused("remote: pre-receive hook declined"))
        val newer = failed(Attention.PushRefused("remote: pre-receive hook declined"))
        val blank = failed(Attention.PushRefused(" "))
        val byId = rows(older, newer, blank).associateBy { it.id }
        val first = byId.getValue(newer.id)
        assertEquals(R.string.home_server_refused, first.chipLabel)
        assertEquals(text(R.string.home_att_refused_help), first.sentence)
        assertEquals("remote: pre-receive hook declined", first.server)
        assertEquals(RowAction.Retry, first.action)
        val repeat = byId.getValue(older.id)
        assertNull(repeat.sentence)
        assertNull(repeat.server)
        assertNull(repeat.action)
        // Without words there is nothing below for the sentence to point at: chip and Retry.
        val silent = byId.getValue(blank.id)
        assertNull(silent.sentence)
        assertNull(silent.server)
        assertEquals(RowAction.Retry, silent.action)
    }

    @Test fun keyChangedWithoutMismatchOffersRetry() {
        val pinned = failed(Attention.KeyChanged("git.example.org", 22))
        val other = failed(Attention.KeyChanged("git.example.org", 2222))
        val asked = mutableListOf<Pair<String, Int>>()
        val byId = rows(pinned, other, hasMismatch = { host, port -> asked += host to port; port == 22 }).associateBy { it.id }
        assertEquals(RowAction.Settings, byId.getValue(pinned.id).action)
        assertEquals(RowAction.Retry, byId.getValue(other.id).action)
        assertEquals(setOf("git.example.org" to 22, "git.example.org" to 2222), asked.toSet())
        val unknown = failed(Attention.KeyChanged("git.example.org", 22))
        assertEquals(RowAction.Retry, rows(unknown, hasMismatch = noMismatch).single().action)
    }

    @Test fun repeatedReasonsCarryOneAction() {
        val signIn = List(3) { failed(Attention.SignInRefused) }
        val refused = List(2) { failed(Attention.PushRefused("Posts are closed today")) }
        val otherWords = failed(Attention.PushRefused("The branch is protected"))
        val keys = List(2) { failed(Attention.KeyNotOnServer) }
        val waiting = item(Waiting(null))
        val shown = rows(*(signIn + refused + otherWords + keys + waiting).toTypedArray())
        val byId = shown.associateBy { it.id }
        // Newest first: the newest row of each cause speaks for it.
        assertEquals(listOf(RowAction.Fix, null, null), signIn.reversed().map { byId.getValue(it.id).action })
        assertEquals(listOf("Posts are closed today", null), refused.reversed().map { byId.getValue(it.id).server })
        assertEquals(listOf(RowAction.Retry, null), refused.reversed().map { byId.getValue(it.id).action })
        assertEquals("The branch is protected", byId.getValue(otherWords.id).server)
        assertEquals(RowAction.Retry, byId.getValue(otherWords.id).action)
        assertEquals(listOf(text(R.string.setup_key_not_on_server), null), keys.reversed().map { byId.getValue(it.id).sentence })
        assertEquals(listOf(RowAction.Fix, null), keys.reversed().map { byId.getValue(it.id).action })
        // Tap and menu stay on every row, the chip too.
        for (item in signIn + refused + otherWords + keys) {
            val row = byId.getValue(item.id)
            assertEquals(RowTap.Edit, row.tap)
            assertEquals(RowMenu.EditDiscard, row.menu)
            assertEquals(ChipKind.Failed, row.chip)
        }
        assertEquals(RowTap.Edit, byId.getValue(waiting.id).tap)
    }

    @Test fun anAttemptedAndAFirstAttemptAreTwoCauses() {
        // Equal reasons whose rows would say different things each keep their own words.
        val first = failed(Attention.OtherDestination)
        val attempted = failed(Attention.OtherDestination, attempted = true)
        val byId = rows(first, attempted).associateBy { it.id }
        assertEquals(attemptHelp, byId.getValue(attempted.id).sentence)
        assertNull(byId.getValue(attempted.id).action)
        assertEquals(text(R.string.home_att_other_site_help), byId.getValue(first.id).sentence)
        assertEquals(RowAction.Edit, byId.getValue(first.id).action)
        // Equal words: one Retry for both.
        val replay = failed(Attention.Failed, attempted = true)
        val fresh = failed(Attention.Failed)
        assertEquals(listOf(RowAction.Retry, null), rows(replay, fresh).map { it.action })
    }

    @Test fun redirectBannerKeepsTheRowRetry() {
        val redirected = failed(Attention.Redirected("a.example.org"))
        val row = rows(redirected, problem = HomeProblem.Redirected("a.example.org")).single()
        assertEquals(RowAction.Retry, row.action)
        assertEquals(text(R.string.home_redirected_host, "a.example.org"), row.sentence)
        assertEquals(RowAction.Retry, rows(failed(Attention.Failed), problem = HomeProblem.Failed).single().action)
    }

    @Test fun signInBannerTakesTheFixAction() {
        val covered = listOf(Attention.KeyNotOnServer, Attention.SignInRefused, Attention.ServerNotTrusted, Attention.KeyUnreadable)
        for (problem in listOf(HomeProblem.SignInRefused, HomeProblem.ServerNotTrusted, HomeProblem.KeyUnreadable)) {
            val taken = covered.map { failed(it) }
            val readOnly = failed(Attention.ReadOnly)
            val author = failed(Attention.NoAuthor)
            val key = failed(Attention.KeyChanged("git.example.org", 22))
            val byId = rows(*(taken + readOnly + author + key).toTypedArray(), problem = problem).associateBy { it.id }
            for (item in taken) {
                val row = byId.getValue(item.id)
                assertNull("$problem", row.action)
                assertEquals("$problem", RowTap.Edit, row.tap)
                assertEquals("$problem", RowMenu.EditDiscard, row.menu)
            }
            // The sentence stays: the banner covers the action only.
            assertEquals(text(R.string.setup_key_not_on_server), byId.getValue(taken[0].id).sentence)
            assertEquals(RowAction.Fix, byId.getValue(readOnly.id).action)
            assertEquals(RowAction.Author, byId.getValue(author.id).action)
            assertEquals(RowAction.Settings, byId.getValue(key.id).action)
        }
    }

    @Test fun keyChangedBannerCoversOnlyItsHostAndPort() {
        val offer = HostKeyOffer("git.example.org", 22, "ssh-ed25519", "SHA256:aGVsbG8gd29ybGQgZnJvbSBleGFtcGxl")
        val banner = HomeProblem.KeyChanged(null, offer)
        val same = failed(Attention.KeyChanged("git.example.org", 22))
        val otherPort = failed(Attention.KeyChanged("git.example.org", 2222))
        val otherHost = failed(Attention.KeyChanged("code.example.org", 22))
        val signIn = failed(Attention.SignInRefused)
        val byId = rows(same, otherPort, otherHost, signIn, problem = banner).associateBy { it.id }
        assertNull(byId.getValue(same.id).action)
        assertEquals(RowAction.Settings, byId.getValue(otherPort.id).action)
        assertEquals(RowAction.Settings, byId.getValue(otherHost.id).action)
        assertEquals(RowAction.Fix, byId.getValue(signIn.id).action)
        // Without a mismatch to show the banner's pin does not cure the row: it keeps Retry.
        assertEquals(RowAction.Retry, rows(failed(Attention.KeyChanged("git.example.org", 22)), problem = banner,
            hasMismatch = noMismatch).single().action)
    }

    @Test fun onlineWaitingAfterGraceIsEditableSendingIsNot() {
        val inGrace = item(Waiting(now + 1))
        val atDeadline = item(Waiting(now))
        val pastDeadline = item(Waiting(now - 1))
        val afterGrace = item(Waiting(null))
        val sending = item(Sending)
        val unfinished = item(Unfinished)
        for (online in listOf(true, false)) {
            val shown = rows(inGrace, atDeadline, pastDeadline, afterGrace, sending, unfinished, online = online)
            val byId = shown.associateBy { it.id }
            val waitingChip = if (online) ChipKind.Sending else ChipKind.Waiting
            val waitingLabel = if (online) R.string.home_sending else R.string.home_waiting
            for (waiting in listOf(inGrace, atDeadline, pastDeadline, afterGrace)) {
                val row = byId.getValue(waiting.id)
                assertEquals("online: $online", waitingChip, row.chip)
                assertEquals("online: $online", waitingLabel, row.chipLabel)
                assertNull(row.sentence)
                assertNull(row.action)
                assertFalse(row.phoneOnlyDiscard)
            }
            assertEquals(RowTap.None, byId.getValue(inGrace.id).tap)
            assertEquals(RowMenu.None, byId.getValue(inGrace.id).menu)
            for (waiting in listOf(atDeadline, pastDeadline, afterGrace)) {
                assertEquals(RowTap.Edit, byId.getValue(waiting.id).tap)
                assertEquals(RowMenu.EditDiscard, byId.getValue(waiting.id).menu)
            }
            val sendingRow = byId.getValue(sending.id)
            assertEquals(ChipKind.Sending, sendingRow.chip)
            assertEquals(R.string.home_sending, sendingRow.chipLabel)
            assertEquals(RowTap.None, sendingRow.tap)
            assertEquals(RowMenu.None, sendingRow.menu)
            assertNull(sendingRow.action)
            val draftRow = byId.getValue(unfinished.id)
            assertEquals(ChipKind.Outline, draftRow.chip)
            assertEquals(R.string.home_unfinished, draftRow.chipLabel)
            assertEquals(RowTap.OpenDraft, draftRow.tap)
            assertEquals(RowMenu.EditDiscard, draftRow.menu)
            assertNull(draftRow.action)
            assertNull(draftRow.sentence)
            assertFalse(draftRow.phoneOnlyDiscard)
        }
        // The deadline is compared on the monotonic clock as a difference, also across its wrap.
        assertEquals(RowMenu.None, rows(item(Waiting(Long.MIN_VALUE + 5)), elapsedNow = Long.MAX_VALUE - 5).single().menu)
    }

    @Test fun attemptedItemsAreDiscardOnly() {
        val waiting = item(Waiting(null), attempted = true)
        val sending = item(Sending, attempted = true)
        val refused = failed(Attention.PushRefused("Posts are closed today"), attempted = true)
        val elsewhere = failed(Attention.OtherDestination, attempted = true)
        val damaged = failed(Attention.Damaged, attempted = true)
        val byId = rows(waiting, sending, refused, elsewhere, damaged).associateBy { it.id }

        val waitingRow = byId.getValue(waiting.id)
        assertEquals(ChipKind.Sending, waitingRow.chip)
        assertEquals(RowTap.None, waitingRow.tap)
        assertEquals(RowMenu.DiscardOnly, waitingRow.menu)
        assertEquals(attemptHelp, waitingRow.sentence)
        assertNull(waitingRow.action)
        assertTrue(waitingRow.phoneOnlyDiscard)

        val sendingRow = byId.getValue(sending.id)
        assertEquals(RowMenu.None, sendingRow.menu)
        assertEquals(RowTap.None, sendingRow.tap)
        assertTrue(sendingRow.phoneOnlyDiscard)

        // Retry keeps the mark, so a refused replay keeps its Retry; only Edit is gone.
        val refusedRow = byId.getValue(refused.id)
        assertEquals(RowAction.Retry, refusedRow.action)
        assertEquals(RowMenu.DiscardOnly, refusedRow.menu)
        assertEquals(RowTap.None, refusedRow.tap)
        assertTrue(refusedRow.phoneOnlyDiscard)

        for (row in listOf(byId.getValue(elsewhere.id), byId.getValue(damaged.id))) {
            assertEquals(attemptHelp, row.sentence)
            assertNull(row.action)
            assertEquals(RowMenu.DiscardOnly, row.menu)
            assertEquals(RowTap.None, row.tap)
            assertTrue(row.phoneOnlyDiscard)
        }
        assertFalse(rows(item(Waiting(null))).single().phoneOnlyDiscard)
    }

    @Test fun failedRowsComeFirstThenNewest() {
        val oldDraft = item(Unfinished)
        val oldFailure = failed(Attention.Failed)
        val waiting = item(Waiting(null))
        val newFailure = failed(Attention.NoAuthor)
        val sending = item(Sending)
        assertEquals(listOf(newFailure, oldFailure, sending, waiting, oldDraft).map { it.id },
            rows(oldDraft, oldFailure, waiting, newFailure, sending).map { it.id })
    }

    @Test fun rowsCarryTheTextAndTheStateLine() {
        val note = item(Waiting(null), draft = draft.copy(draft = true, language = "pl"))
        val titled = item(Unfinished, draft = draft.copy(title = "  Ferry at dawn ", language = null))
        val long = item(Unfinished, draft = PostDraft("a".repeat(199) + "\uD83D\uDE00" + "b".repeat(50), "src/content/post"))
        val byId = rows(note, titled, long).associateBy { it.id }
        assertEquals("Rain over the old bridge. The square was empty.\n\n#Bridge", byId.getValue(note.id).text)
        assertFalse(byId.getValue(note.id).titled)
        assertTrue(byId.getValue(note.id).draft)
        assertEquals("pl", byId.getValue(note.id).language)
        assertEquals("Ferry at dawn", byId.getValue(titled.id).text)
        assertTrue(byId.getValue(titled.id).titled)
        assertFalse(byId.getValue(titled.id).draft)
        assertNull(byId.getValue(titled.id).language)
        // A long text is cut before a surrogate pair it would split, and ends in three dots.
        assertEquals("a".repeat(199) + "...", byId.getValue(long.id).text)
    }

    @Test fun chipLabelsFitTwentyEightCharacters() {
        val labels = (cases.map { failed(it.reason) } + item(Unfinished) + item(Waiting(null)) + item(Sending))
            .flatMap { listOf(rows(it, online = true).single().chipLabel, rows(it, online = false).single().chipLabel) }
            .toSet()
        assertEquals(27, labels.size)
        val names = R.string::class.java.fields.associate { it.getInt(null) to it.name }
        for (file in listOf("src/main/res/values/strings.xml", "src/main/res/values-pl/strings.xml")) {
            val texts = strings(File(file))
            for (label in labels) {
                val name = checkNotNull(names[label]) { "no string has the id $label" }
                val shown = checkNotNull(texts[name]) { "$file lacks $name" }
                assertFalse("$file: $name keeps an escape", shown.contains('\\'))
                assertTrue("$file: $name is \"$shown\" (${shown.length})", shown.length <= 28)
            }
        }
    }

    /** The plain strings of a resource file, with the escapes Android removes. */
    private fun strings(file: File): Map<String, String> {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        val nodes = root.getElementsByTagName("string")
        return (0 until nodes.length).map { nodes.item(it) as Element }.associate { element ->
            element.getAttribute("name") to element.textContent.replace("\\'", "'").replace("\\\"", "\"")
        }
    }
}
