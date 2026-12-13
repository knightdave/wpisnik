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

/** Accept shares on Main in arrival order. Only a draft ID or a failure survives the copy. */
internal class ShareInbox(private val app: WpisnikApp) {
    class Result(val draftId: String?)

    private val saved = MutableStateFlow<List<Result>>(emptyList())
    val results = saved.asStateFlow()
    private var copying: Job? = null

    fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val previous = copying
        copying = app.processScope.launch {
            previous?.join()
            val id = app.container.saveSharedDraft(intent) { uri ->
                app.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
            }
            saved.update { it + Result(id) }
        }
    }

    fun consume(result: Result) {
        saved.update { it - result }
    }
}

/** Copy the whole group under the temporary grant, then make one new Unfinished item visible. */
internal suspend fun AppContainer.saveSharedDraft(intent: Intent, granted: (Uri) -> Boolean): String? {
    try {
        val share = parse(intent) ?: return null
        if (share.images.any { !photoInputs.accepts(it) } || !share.images.all(granted)) return null
        val photos = photoInputs.picked(share.images, emptyList()) ?: return null
        val profile = siteStore.load()?.profile
        val folder = profile?.defaultFolder.orEmpty()
        val offered = profile?.folders?.firstOrNull { it.path == folder && it.languageKey != null }?.languages.orEmpty()
        val language = prefs.defaultLanguage.value?.takeIf { it in offered } ?: offered.firstOrNull()
        return outbox.saveDraft(null, PostDraft(share.text, folder, language = language, photos = photos,
            awaitingSetup = profile == null))
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // An untrusted parcel or a revoked grant is a failed share. Never echo provider messages.
        return null
    }
}

private data class Share(val text: String, val images: List<Uri>)

@Suppress("DEPRECATION") // Inspect the actual types, including each list element, before using any part.
private fun parse(intent: Intent): Share? {
    val multiple = when (intent.action) {
        Intent.ACTION_SEND -> false
        Intent.ACTION_SEND_MULTIPLE -> true
        else -> return null
    }
    val extras = intent.extras
    val clip = intent.clipData
    if (clip != null && clip.itemCount !in 1..PostPhotos.LIMIT) return null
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
            if (!multiple || value.size !in 1..PostPhotos.LIMIT) return null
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
        if (intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) return null
    }
    return Share(caption, streams)
}
