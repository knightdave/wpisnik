package pl.rycerz.wpisnik.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import pl.rycerz.wpisnik.WpisnikApp
import pl.rycerz.wpisnik.core.post.PostPhotos

internal val PHOTO_SIZES = listOf(2048, 1600, 1280)
private const val DEFAULT_PHOTO_SIZE = 2048
internal val PHOTO_COUNTS = listOf(10, 20, 50, PostPhotos.LIMIT)
internal const val DEFAULT_PHOTO_COUNT = 50

class AppPrefs(context: Context) {
    private val settings = (context.applicationContext as WpisnikApp).settings
    val dynamicColor: StateFlow<Boolean> get() = settings.dynamicColor
    val startFormatted: StateFlow<Boolean> get() = settings.startFormatted
    val defaultLanguage: StateFlow<String?> get() = settings.defaultLanguage
    val photoSize: StateFlow<Int> get() = settings.photoSize
    val photoCount: StateFlow<Int> get() = settings.photoCount

    fun setDynamicColor(on: Boolean): Boolean = settings.setDynamicColor(on)
    fun setStartFormatted(on: Boolean): Boolean = settings.setStartFormatted(on)
    fun setDefaultLanguage(code: String?): Boolean = settings.setDefaultLanguage(code)
    fun setPhotoSize(px: Int): Boolean = settings.setPhotoSize(px)
    fun setPhotoCount(count: Int): Boolean = settings.setPhotoCount(count)
}

internal class SettingsStore(private val prefs: SharedPreferences) {
    private val _dynamicColor = MutableStateFlow(prefs.getBoolean(KEY_DYNAMIC_COLOR, false))
    private val _startFormatted = MutableStateFlow(prefs.getBoolean(KEY_START_FORMATTED, false))
    private val _defaultLanguage = MutableStateFlow(prefs.getString(KEY_DEFAULT_LANGUAGE, null))
    private val _photoSize = MutableStateFlow(
        prefs.getInt(KEY_PHOTO_SIZE, DEFAULT_PHOTO_SIZE).takeIf { it in PHOTO_SIZES } ?: DEFAULT_PHOTO_SIZE,
    )
    private val _photoCount = MutableStateFlow(
        prefs.getInt(KEY_PHOTO_COUNT, DEFAULT_PHOTO_COUNT).takeIf { it in PHOTO_COUNTS } ?: DEFAULT_PHOTO_COUNT,
    )

    val dynamicColor = _dynamicColor.asStateFlow()
    val startFormatted = _startFormatted.asStateFlow()
    val defaultLanguage = _defaultLanguage.asStateFlow()
    val photoSize = _photoSize.asStateFlow()
    val photoCount = _photoCount.asStateFlow()

    fun setDynamicColor(on: Boolean): Boolean = write(_dynamicColor, on) { putBoolean(KEY_DYNAMIC_COLOR, on) }
    fun setStartFormatted(on: Boolean): Boolean = write(_startFormatted, on) { putBoolean(KEY_START_FORMATTED, on) }
    fun setDefaultLanguage(code: String?): Boolean =
        write(_defaultLanguage, code) { putString(KEY_DEFAULT_LANGUAGE, code) }

    fun setPhotoSize(px: Int): Boolean {
        require(px in PHOTO_SIZES) { "Unsupported photo size: $px" }
        return write(_photoSize, px) { putInt(KEY_PHOTO_SIZE, px) }
    }

    fun setPhotoCount(count: Int): Boolean {
        require(count in PHOTO_COUNTS) { "Unsupported photo limit: $count" }
        return write(_photoCount, count) { putInt(KEY_PHOTO_COUNT, count) }
    }

    /** Serialize the storage write and its notification across all preference handles. */
    @Synchronized
    private fun <T> write(flow: MutableStateFlow<T>, value: T, edit: SharedPreferences.Editor.() -> Unit): Boolean {
        // A failed commit can still change SharedPreferences' in-memory map. Begin with the
        // last saved values so a later write cannot accidentally persist a failed change.
        val editor = prefs.edit()
            .putBoolean(KEY_DYNAMIC_COLOR, dynamicColor.value)
            .putBoolean(KEY_START_FORMATTED, startFormatted.value)
            .putString(KEY_DEFAULT_LANGUAGE, defaultLanguage.value)
            .putInt(KEY_PHOTO_SIZE, photoSize.value)
            .putInt(KEY_PHOTO_COUNT, photoCount.value)
        editor.edit()
        val saved = editor.commit()
        if (saved) flow.value = value
        return saved
    }

    private companion object {
        const val KEY_DYNAMIC_COLOR = "dynamic_color"
        const val KEY_START_FORMATTED = "start_formatted"
        const val KEY_DEFAULT_LANGUAGE = "default_language"
        const val KEY_PHOTO_SIZE = "photo_size"
        const val KEY_PHOTO_COUNT = "photo_count"
    }
}
