package pl.rycerz.wpisnik.ui.home

import androidx.annotation.StringRes
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.regularMode
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.FolderProblem
import pl.rycerz.wpisnik.outbox.FolderRepair
import pl.rycerz.wpisnik.outbox.OutboxItem
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.ui.parts.ChipKind
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId

/** A text the screen looks up: a string resource and its format arguments. */
data class UiText(@StringRes val id: Int, val args: List<String> = emptyList())

/** What a tap on the row does: open the Unfinished draft, Edit the queued item (`OutboxActions.edit`), or nothing. */
enum class RowTap { OpenDraft, Edit, None }

/** What the three dots offer; None: no button. */
enum class RowMenu { EditDiscard, DiscardOnly, None }

/** The one action on the state line of a failed item (E.3). */
enum class RowAction { Read, CheckFolder, Fix, Settings, Author, Retry, SendAgain, Edit, SavePhoto, Resolve, AllowPhotos, PhotoLogin }

/** One row of the card "On this phone" (D.4), ready to draw: every text is still a resource. */
data class OnPhoneRow(
    val id: String, val text: String, val titled: Boolean,
    val chip: ChipKind, @StringRes val chipLabel: Int, val draft: Boolean, val language: String?,
    val sentence: UiText?, val server: String?, val action: RowAction?,
    val tap: RowTap, val menu: RowMenu, val phoneOnlyDiscard: Boolean,   // true: Discard says home_discard_text_phone
    val reason: Attention? = null,   // a stopped item's attention, the one this row shows: its Retry acts on it
    val photoCount: Int = 0,
    val thumbnail: DraftPhoto? = null,
    val deleting: Boolean = false,
    val editing: Boolean = false,
    val canOverwrite: Boolean = false,
    val mayHaveLanded: Boolean = false,
    val dueAt: OffsetDateTime? = null,
    val displayZone: ZoneId? = null,
    val displayYear: Int? = null,
    @StringRes val warning: Int? = null,
    val repositories: List<UiText> = emptyList(),
    val redirect: Boolean = false,
    val repair: FolderRepair? = null,
)

/**
 * The card's rows (E.3), failed ones first, then newest first. A waiting item shows the Sending chip while [online], the
 * Waiting chip otherwise; while its Undo deadline (compared with [elapsedNow] on the same clock) has not passed, it has no
 * tap and no menu. An item that may already be on the site (an attempt mark, or Uncertain) is never offered Edit
 * (Decision 16): its row has Discard only, which then says that only the copy on this phone goes. One cause, one action:
 * among rows with an equal reason that would say the same, only the first carries sentence, server words and action.
 * A row loses its action to the [problem] banner only where the banner's own action cures that reason (Decision 17).
 */
fun onPhoneRows(items: List<OutboxItem>, online: Boolean, problem: HomeProblem?,
    hasMismatch: (host: String, port: Int) -> Boolean, elapsedNow: Long,
    wallNow: Long = System.currentTimeMillis(), address: String? = null, repaired: (FolderRepair) -> Boolean = { false }): List<OnPhoneRow> {
    val ordered = items.sortedWith(
        compareBy<OutboxItem> { it.state !is OutboxState.NeedsAttention }.thenByDescending { it.seq },
    )
    val spoken = HashSet<Cause>()
    return ordered.map { item ->
        val base = rowOf(item, online, address ?: item.queued?.destination?.address, hasMismatch, elapsedNow, wallNow)
        val row = if (item.queued?.folders != null) base.withFolders(item, online) else base
        if ((item.state as? OutboxState.Waiting)?.behindFolder == true && row.chip != ChipKind.Scheduled)
            return@map row.copy(chip = ChipKind.Waiting,
                chipLabel = if (row.deleting) R.string.pair_waiting_delete else R.string.pair_waiting)
        if (item.queued?.folders != null) {
            val issue = row.repair
            if (issue != null && item.queued.folders.problem?.generation != null &&
                (row.action == RowAction.Fix || row.action == RowAction.CheckFolder || row.action == RowAction.Settings) &&
                repaired(issue)) return@map row.copy(action = RowAction.Retry, sentence = says(R.string.pair_retry))
            return@map row
        }
        val reason = (item.state as? OutboxState.NeedsAttention)?.reason ?: return@map row
        val first = spoken.add(Cause(reason, row.sentence, row.server, row.action))
        when {
            row.action == RowAction.SavePhoto || row.action == RowAction.Resolve -> row
            // The same photo may need a separate edit in each of several posts.
            row.action == RowAction.Edit && reason is Attention.Stale && reason.existing -> row
            !first -> row.copy(sentence = null, server = null, action = null)
            bannerCures(problem, reason, row.action) -> row.copy(action = null)
            else -> row
        }
    }
}

/** A marked pair has a single safe action. The post can be visible in a folder already.
 * Keep the warning, the failed repository and the server's own refusal separate. */
private fun OnPhoneRow.withFolders(item: OutboxItem, online: Boolean): OnPhoneRow {
    val queued = item.queued ?: return this
    val folders = queued.folders ?: return this
    val locked = queued.attempted
    val cause = folders.problem?.cause
    val root = folders.problem?.root
    val child = root != null
    val paths = buildList {
        if (root != null) add(UiText(R.string.pair_check_folder, listOf(root)))
        else if (reason != null && cause == null && reason !is Attention.OtherDestination)
            add(says(R.string.pair_site))
        for (path in folders.roots) if (path != root)
            add(UiText(R.string.pair_related, listOf(path)))
    }
    val row = copy(
        warning = if (!locked) null else if (deleting) R.string.pair_delete_warning else R.string.pair_warning,
        repositories = paths,
        repair = if (reason != null && folders.revision != null)
            FolderRepair(id, queued.destination, reason, root, folders.revision) else null,
        tap = if (locked) RowTap.None else tap,
        menu = if (locked) RowMenu.None else menu,
    )
    if (reason == null) {
        if (!locked) return this
        val offline = !online && item.state is OutboxState.Waiting
        return row.copy(chipLabel = if (!offline && folders.updated) R.string.pair_updating else chipLabel,
            sentence = says(if (offline) R.string.pair_offline else R.string.pair_pending))
    }
    if (!locked && (reason is Attention.Stale || reason == Attention.OtherDestination && cause == null)) return this
    val explanation = when (reason) {
        Attention.OtherDestination, Attention.DraftRuleChanged -> when {
            reason == Attention.DraftRuleChanged -> R.string.pair_destination
            cause == FolderProblem.Cause.MissingBranch -> R.string.pair_missing_branch
            cause == FolderProblem.Cause.Files -> R.string.pair_files
            cause == FolderProblem.Cause.Version -> if (locked) R.string.pair_version else R.string.pair_differ
            locked -> R.string.pair_destination
            else -> R.string.pair_changed
        }
        Attention.NoFilter -> if (child) R.string.pair_folder_download else R.string.pair_site_download
        Attention.KeyNotOnServer, Attention.SignInRefused, Attention.KeyUnreadable, Attention.NotFound ->
            if (child) R.string.pair_folder_login else R.string.pair_site_login
        Attention.ServerNotTrusted, is Attention.KeyChanged -> if (child) R.string.pair_folder_key else R.string.pair_site_key
        Attention.ReadOnly, is Attention.PushRefused -> if (child) R.string.pair_folder_write else R.string.pair_site_write
        Attention.Damaged -> R.string.pair_damaged
        Attention.Failed -> R.string.pair_retry
        is Attention.PhotoUpload -> if (reason.problem == LfsProblem.Consent) R.string.pair_consent else null
        else -> null
    }
    val next = when {
        explanation == R.string.pair_changed || explanation == R.string.pair_missing_branch -> RowAction.CheckFolder
        reason == Attention.NoFilter || reason == Attention.SignInRefused || reason == Attention.KeyNotOnServer ||
            reason == Attention.KeyUnreadable || reason == Attention.NotFound || reason == Attention.ServerNotTrusted ||
            reason == Attention.ReadOnly -> if (child) RowAction.CheckFolder else RowAction.Fix
        reason is Attention.KeyChanged -> if (child) RowAction.CheckFolder else action
        reason == Attention.NoAuthor -> RowAction.Author
        action == RowAction.AllowPhotos || action == RowAction.PhotoLogin -> action
        else -> RowAction.Retry
    }
    return row.copy(
        chipLabel = when {
            locked && deleting -> R.string.pair_delete_stopped
            reason == Attention.OtherDestination || reason == Attention.DraftRuleChanged -> R.string.pair_check
            else -> chipLabel
        },
        sentence = explanation?.let(::says) ?: sentence,
        redirect = reason is Attention.Redirected,
        action = next,
        repair = if (next == RowAction.Retry) null else row.repair,
    )
}

/** Rows with an equal reason and equal words are one cause. */
private data class Cause(val reason: Attention, val sentence: UiText?, val server: String?, val action: RowAction?)

private fun rowOf(item: OutboxItem, online: Boolean, address: String?, hasMismatch: (String, Int) -> Boolean, elapsedNow: Long,
    wallNow: Long): OnPhoneRow {
    val draft = item.draft
    val photos = PostPhotos.referenced(draft)
    val deleting = item.queued?.deleting == true
    val title = if (deleting) item.queued.title else draft.title?.trim().orEmpty()
    val titled = title.isNotEmpty()
    val text = (if (titled) title else draft.text.trim().ifEmpty { draft.description?.trim().orEmpty() }).shortened()
    val attempted = item.queued?.attempted == true
    val copying = item.queued?.copying == true
    val editing = item.editing && !copying
    val attemptHelp = says(when {
        deleting -> R.string.home_att_attempt_delete
        editing -> R.string.home_att_attempt_update
        copying -> R.string.home_att_attempt_copy
        else -> R.string.home_att_attempt_help
    })
    val sending = if (deleting) R.string.home_deleting else R.string.home_sending
    val waiting = if (deleting) R.string.home_waiting_delete else R.string.home_waiting
    val waitingChip = if (online) ChipKind.Sending to sending else ChipKind.Waiting to waiting
    val base = OnPhoneRow(
        item.id, text, titled, ChipKind.Outline, R.string.home_unfinished, draft.draft,
        draft.language?.takeIf { it.isNotBlank() }, sentence = null, server = null, action = null, tap = RowTap.None,
        menu = RowMenu.None, phoneOnlyDiscard = attempted || deleting || item.editing,
        deleting = deleting, editing = editing || deleting,
        mayHaveLanded = attempted || (item.state as? OutboxState.NeedsAttention)?.reason is Attention.Uncertain,
        photoCount = photos.size, thumbnail = photos.firstOrNull(), dueAt = item.queued?.dueAt,
    )
    return when (val state = item.state) {
        OutboxState.Unfinished -> base.copy(tap = RowTap.OpenDraft, menu = RowMenu.EditDiscard)
        is OutboxState.Waiting -> {
            // A previous attempt can still need reconciliation, even if the clock has since gone back.
            val chip = if (!attempted && base.dueAt != null && base.dueAt.toInstant().toEpochMilli() > wallNow) {
                val zone = ZoneId.systemDefault()
                base.copy(chip = ChipKind.Scheduled, chipLabel = R.string.send_scheduled,
                    displayZone = zone, displayYear = Instant.ofEpochMilli(wallNow).atZone(zone).year)
            } else base.copy(chip = waitingChip.first, chipLabel = waitingChip.second)
            val undoOffered = state.undoUntil?.let { it - elapsedNow > 0 } == true
            when {
                undoOffered -> chip
                attempted -> chip.copy(menu = RowMenu.DiscardOnly, sentence = attemptHelp)
                deleting -> chip.copy(menu = RowMenu.DiscardOnly)
                else -> chip.copy(tap = RowTap.Edit, menu = RowMenu.EditDiscard)
            }
        }
        OutboxState.Sending -> base.copy(chip = ChipKind.Sending, chipLabel = sending)
        is OutboxState.NeedsAttention -> {
            val stale = state.reason as? Attention.Stale
            if (stale?.existing == true && !attempted) {
                // The post still matches, but one of its images does not. Reopen the saved
                // edit so the writer can change that reference without overwriting the image.
                if (!deleting && item.queued != null && stale.path != item.queued.path) {
                    return base.copy(
                        chip = ChipKind.Failed, chipLabel = R.string.home_check_photo,
                        sentence = says(if (copying) R.string.home_check_copy_photo else R.string.home_check_photo_help),
                        server = stale.path, reason = stale, phoneOnlyDiscard = true,
                        action = RowAction.Edit, tap = RowTap.Edit, menu = RowMenu.EditDiscard,
                    )
                }
                val overwrite = !deleting && item.queued?.copying == false && stale.path == item.queued.path &&
                    stale.actualBlobId != null && stale.actualMode?.let(::regularMode) == true
                return base.copy(chip = ChipKind.Failed, chipLabel = R.string.home_changed_site, reason = stale,
                    action = RowAction.Resolve, canOverwrite = overwrite, phoneOnlyDiscard = true)
            }
            val reason = reasonOf(state.reason, address, hasMismatch)
            val locked = attempted || state.reason is Attention.Uncertain ||
                (state.reason as? Attention.Stale)?.missingFromPost == true
            val advice = when {
                attempted && item.queued.folders == null && state.reason is Attention.PhotoUpload -> attemptHelp
                state.reason !is Attention.Uncertain -> reason.sentence
                deleting -> says(R.string.home_att_uncertain_delete)
                editing -> says(R.string.home_att_uncertain_update)
                copying -> says(R.string.home_att_uncertain_copy)
                else -> reason.sentence
            }
            val row = base.copy(chip = ChipKind.Failed, chipLabel = reason.label, sentence = advice,
                server = reason.server,
                action = if (attempted && state.reason == Attention.PhotoUpload(LfsProblem.Missing))
                    RowAction.Retry else reason.action,
                phoneOnlyDiscard = base.phoneOnlyDiscard || locked, reason = state.reason)
            when {
                // After a possible push, check the operation's outcome on the original site before acting.
                attempted && reason.action == RowAction.Edit ->
                    row.copy(sentence = attemptHelp, action = null, menu = RowMenu.DiscardOnly)
                locked || deleting -> row.copy(menu = RowMenu.DiscardOnly)
                else -> row.copy(tap = RowTap.Edit, menu = RowMenu.EditDiscard)
            }
        }
    }
}

private class Reason(@StringRes val label: Int, val sentence: UiText?, val action: RowAction?, val server: String? = null)

private fun says(@StringRes id: Int) = UiText(id)

/**
 * E.3's table: one branch per reason and no other, so a new reason does not compile until it has its row. A refused push
 * whose server said nothing (blank words) carries no sentence: the sentence tells the user to read the server's words
 * below it, and there are none. Its row keeps the chip and Retry.
 */
private fun reasonOf(attention: Attention, address: String?, hasMismatch: (String, Int) -> Boolean): Reason = when (attention) {
    Attention.KeyNotOnServer -> Reason(R.string.home_att_key_missing, says(R.string.setup_key_not_on_server), RowAction.Fix)
    Attention.SignInRefused -> Reason(R.string.home_sign_in_refused, null, RowAction.Fix)
    Attention.ReadOnly -> if (address?.let(RemoteAddress::parse)?.kind == RemoteAddress.Kind.HTTPS) {
        Reason(R.string.home_att_https_read_only, says(R.string.setup_https_read_only), RowAction.Fix)
    } else Reason(R.string.home_att_read_only, says(R.string.setup_read_only), RowAction.Fix)
    // A pin needs the mismatch to show; once it is gone, only a new attempt can tell.
    is Attention.KeyChanged -> Reason(R.string.home_key_changed, null,
        if (hasMismatch(attention.host, attention.port)) RowAction.Settings else RowAction.Retry)
    Attention.ServerNotTrusted -> Reason(R.string.home_att_unknown_server, says(R.string.home_server_not_trusted), RowAction.Fix)
    Attention.KeyUnreadable -> Reason(R.string.home_att_key_unreadable, says(R.string.home_key_unreadable), RowAction.Fix)
    Attention.NoAuthor -> Reason(R.string.home_att_no_author, says(R.string.composer_author_help), RowAction.Author)
    is Attention.Redirected -> Reason(R.string.home_att_redirected,
        attention.host?.let { UiText(R.string.home_redirected_host, listOf(it)) } ?: says(R.string.home_redirected), RowAction.Retry)
    // The server's words say what is wrong; the sentence above them says what to do, and needs them below it.
    is Attention.PushRefused -> attention.message.takeIf { it.isNotBlank() }.let { words ->
        Reason(R.string.home_server_refused, words?.let { says(R.string.home_att_refused_help) }, RowAction.Retry, server = words)
    }
    Attention.NotFound -> Reason(R.string.home_att_not_found, says(R.string.setup_not_found), RowAction.Retry)
    Attention.NoFilter -> Reason(R.string.home_att_no_filter, says(R.string.setup_no_filter), RowAction.Fix)
    Attention.Failed -> Reason(R.string.home_att_failed, null, RowAction.Retry)
    is Attention.PhotoUpload -> when (attention.problem) {
        LfsProblem.Missing -> Reason(R.string.home_lfs_missing, says(R.string.home_lfs_missing_help), null)
        LfsProblem.Access -> Reason(R.string.home_lfs_access, says(R.string.home_lfs_access_help),
            if (attention.request == null) RowAction.Retry else RowAction.PhotoLogin)
        LfsProblem.Trust -> Reason(R.string.home_lfs_trust, says(R.string.home_lfs_trust_help), RowAction.Retry)
        LfsProblem.Invalid -> Reason(R.string.home_lfs_invalid, says(R.string.home_lfs_invalid_help), RowAction.Retry)
        LfsProblem.Consent -> Reason(R.string.home_lfs_consent, says(R.string.home_lfs_consent_help),
            if (attention.request == null) RowAction.Retry else RowAction.AllowPhotos)
        LfsProblem.LocalNetwork -> Reason(R.string.home_lfs_local, says(R.string.home_lfs_local_help), RowAction.Retry)
        LfsProblem.Retry -> Reason(R.string.home_att_failed, null, RowAction.Retry)
    }
    is Attention.Stale -> if (attention.missingFromPost) Reason(
        R.string.home_att_photo_missing, says(R.string.home_att_photo_missing_help), RowAction.SavePhoto, server = attention.path,
    ) else Reason(R.string.home_att_name_taken, if (attention.photo) says(R.string.home_att_photo_taken_help) else null,
        if (attention.photo) RowAction.Edit else RowAction.Retry, server = attention.path)
    is Attention.Uncertain -> Reason(R.string.home_att_uncertain, says(R.string.home_att_uncertain_help), RowAction.SendAgain)
    Attention.OtherDestination -> Reason(R.string.home_att_other_site, says(R.string.home_att_other_site_help), RowAction.Edit)
    Attention.DraftRuleChanged -> Reason(R.string.home_att_draft_rule, says(R.string.home_att_resend_help), RowAction.Edit)
    Attention.NoFreeName -> Reason(R.string.home_att_no_name, says(R.string.home_att_no_name_help), RowAction.Edit)
    Attention.Damaged -> Reason(R.string.home_att_damaged, says(R.string.home_att_resend_help), RowAction.Edit)
}

/**
 * Decision 17: the banner's Fix leads to the sign-in screen, whose adoption retries these four reasons; its Settings pins
 * the key of its own host and port only, which cures a row that would offer that pin. Its Retry only refreshes Home.
 */
private fun bannerCures(problem: HomeProblem?, reason: Attention, action: RowAction?): Boolean = when (problem) {
    HomeProblem.NoFilter -> reason == Attention.NoFilter
    HomeProblem.SignInRefused, HomeProblem.ServerNotTrusted, HomeProblem.KeyUnreadable ->
        reason == Attention.KeyNotOnServer || reason == Attention.SignInRefused || reason == Attention.ServerNotTrusted ||
            reason == Attention.KeyUnreadable
    is HomeProblem.KeyChanged ->
        reason is Attention.KeyChanged && action == RowAction.Settings && reason.host == problem.offered.host &&
            reason.port == problem.offered.port
    is HomeProblem.Redirected, HomeProblem.SecureConnectionFailed, HomeProblem.CheckFolder, HomeProblem.Failed, null -> false
}

/** At most 200 UTF-16 units of the text, never cut inside a surrogate pair, plus three dots after a cut (trimmed first). */
private fun String.shortened(): String {
    if (length <= MAX_TEXT_UNITS) return this
    val splitPair = this[MAX_TEXT_UNITS - 1].isHighSurrogate() && this[MAX_TEXT_UNITS].isLowSurrogate()
    return substring(0, if (splitPair) MAX_TEXT_UNITS - 1 else MAX_TEXT_UNITS).trimEnd() + "..."
}

private const val MAX_TEXT_UNITS = 200
