package pl.rycerz.wpisnik.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import pl.rycerz.wpisnik.WpisnikApp

class AppPrefs(context: Context) {
    private val settings = (context.applicationContext as WpisnikApp).settings
    val dynamicColor: StateFlow<Boolean> get() = settings.dynamicColor
    fun setDynamicColor(on: Boolean): Boolean = settings.setDynamicColor(on)
}

internal class SettingsStore(private val prefs: SharedPreferences) {
    private val _dynamicColor = MutableStateFlow(prefs.getBoolean(KEY_DYNAMIC_COLOR, false))
    val dynamicColor: StateFlow<Boolean> = _dynamicColor.asStateFlow()

    /** Serialize the storage write and its notification across all preference handles. */
    @Synchronized
    fun setDynamicColor(on: Boolean): Boolean {
        val saved = prefs.edit().putBoolean(KEY_DYNAMIC_COLOR, on).commit()
        if (saved) _dynamicColor.value = on
        return saved
    }

    private companion object { const val KEY_DYNAMIC_COLOR = "dynamic_color" }
}
