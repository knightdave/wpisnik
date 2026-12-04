package pl.rycerz.wpisnik

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class SmokeTest {
    @Test fun appNameIsWpisnikInBothLanguages() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("Wpisnik", context.getString(R.string.app_name))
        val pl = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("pl")) }
        assertEquals("Wpisnik", context.createConfigurationContext(pl).getString(R.string.app_name))
    }
}
