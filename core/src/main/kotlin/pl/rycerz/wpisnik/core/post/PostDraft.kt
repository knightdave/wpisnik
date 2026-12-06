package pl.rycerz.wpisnik.core.post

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
)
