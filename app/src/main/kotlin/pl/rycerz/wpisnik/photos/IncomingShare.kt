package pl.rycerz.wpisnik.photos

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import pl.rycerz.wpisnik.AppContainer
import pl.rycerz.wpisnik.WpisnikApp
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostPhotos

internal enum class ShareProblem { Invalid, Access, Count, Photo, Total, Save }

/** Accept shares on Main in arrival order. Only a draft ID or a failure survives the copy. */
internal class ShareInbox(private val app: WpisnikApp) {
    class Result(val draftId: String?, val problem: ShareProblem?)

    private val saved = MutableStateFlow<List<Result>>(emptyList())
    val results = saved.asStateFlow()
    private var copying: Job? = null
    private val pending = MutableStateFlow(0)
    val inProgress = pending.asStateFlow()

    fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val previous = copying
        pending.update { it + 1 }
        copying = app.processScope.launch {
            try {
                previous?.join()
                var problem: ShareProblem? = null
                val id = app.container.saveSharedDraft(intent, granted = { uri ->
                    app.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
                }, failed = { problem = it })
                saved.update { it + Result(id, problem) }
            } finally {
                pending.update { it - 1 }
            }
        }
    }

    fun consume(result: Result) {
        saved.update { it - result }
    }
}

/** Copy the whole group under the temporary grant, then make one new Unfinished item visible. */
internal suspend fun AppContainer.saveSharedDraft(
    intent: Intent, granted: (Uri) -> Boolean, failed: (ShareProblem) -> Unit = {},
): String? {
    var reason = ShareProblem.Invalid
    fun refuse(): String? {
        failed(reason)
        return null
    }
    try {
        val share = parse(intent) { reason = it } ?: return refuse()
        reason = ShareProblem.Access
        if (share.images.any { !photoInputs.accepts(it) } || !share.images.all(granted)) return refuse()
        val photos = photoInputs.picked(share.images, emptyList()) {
            reason = when (it) {
                PhotoFailure.Read -> ShareProblem.Photo
                PhotoFailure.Save -> ShareProblem.Save
                PhotoFailure.Total -> ShareProblem.Total
            }
        } ?: return refuse()
        reason = ShareProblem.Save
        val profile = siteStore.load()?.profile
        val folder = profile?.defaultFolder.orEmpty()
        val offered = profile?.folders?.firstOrNull { it.path == folder && it.languageKey != null }?.languages.orEmpty()
        val language = prefs.defaultLanguage.value?.takeIf { it in offered } ?: offered.firstOrNull()
        return outboxActions.saveDraft(null, PostDraft(share.text, folder, language = language, photos = photos,
            awaitingSetup = profile == null)) ?: refuse()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // An untrusted parcel or a revoked grant is a failed share. Never echo provider messages.
        return refuse()
    }
}

private data class Share(val text: String, val images: List<Uri>)

@Suppress("DEPRECATION") // Inspect the actual types, including each list element, before using any part.
private fun parse(intent: Intent, problem: (ShareProblem) -> Unit): Share? {
    fun validCount(count: Int): Boolean {
        if (count > PostPhotos.LIMIT) problem(ShareProblem.Count)
        return count in 1..PostPhotos.LIMIT
    }
    val multiple = when (intent.action) {
        Intent.ACTION_SEND -> false
        Intent.ACTION_SEND_MULTIPLE -> true
        else -> return null
    }
    val extras = intent.extras
    val clip = intent.clipData
    if (clip != null && !validCount(clip.itemCount)) return null
    val clipped = buildList {
        if (clip != null) for (index in 0 until clip.itemCount) {
            val item = clip.getItemAt(index)
            if (item.intent != null) return null
            item.uri?.let { add(it) }
        }
    }
    // Text senders may grant a URI solely for the system share sheet's link preview.
    // Leave it unopened. An explicit stream must still agree with an image MIME type.
    val image = intent.type?.startsWith("image/") == true
    val streams = when (val value = extras?.get(Intent.EXTRA_STREAM)) {
        null -> if (image) clipped else emptyList()
        is Uri -> if (multiple) return null else listOf(value)
        is ArrayList<*> -> {
            if (!multiple || !validCount(value.size)) return null
            value.map { it as? Uri ?: return null }
        }
        else -> return null
    }
    // Many senders repeat the same URIs in ClipData to convey the grants. Do not merge two different lists.
    if (image && clipped.isNotEmpty() && streams != clipped) return null
    // A group can have one caption or a parallel list. Keep the sender's order and take the text only once.
    val caption = when (val value = extras?.get(Intent.EXTRA_TEXT)) {
        null -> if (clip == null) "" else (0 until clip.itemCount)
            .mapNotNull { clip.getItemAt(it).text?.toString() }.joinToString("\n")
        is CharSequence -> value.toString()
        is ArrayList<*> -> {
            if (!multiple || value.size != streams.size) return null
            value.mapNotNull {
                when (it) {
                    null -> null
                    is CharSequence -> it.toString()
                    else -> return null
                }
            }.joinToString("\n")
        }
        else -> return null
    }
    if (streams.isEmpty()) {
        if (multiple || intent.type != "text/plain" || caption.isBlank()) return null
    } else {
        if (!image || (!multiple && streams.size != 1)) return null
        if (intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) {
            problem(ShareProblem.Access)
            return null
        }
    }
    return Share(caption, streams)
}
