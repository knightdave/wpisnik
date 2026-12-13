package pl.rycerz.wpisnik.core.post

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/** What the composer holds. A null or blank title or description is automatic. Persisted inside outbox records. */
@Serializable
data class PostDraft(
    val text: String,                 // as typed, hashtag block included
    val folder: String,               // a Folder.path of the profile
    val title: String? = null,
    val description: String? = null,
    val language: String? = null,
    val draft: Boolean = false,
    // The outbox writes other defaults. Preserve the byte budget of existing text-only records.
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val photos: List<DraftPhoto> = emptyList(),
    // A share received before setup has no folder yet. The empty path could itself be a valid choice.
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val awaitingSetup: Boolean = false,
)
