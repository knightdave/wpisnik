package pl.rycerz.wpisnik

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import pl.rycerz.wpisnik.ui.AppNav
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as WpisnikApp).container
        setContent {
            WpisnikTheme(dynamicColor = container.prefs.dynamicColor.collectAsState().value) {
                AppNav(container)
            }
        }
    }
}
