package pl.rycerz.wpisnik

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.ui.AppNav
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as WpisnikApp
        if (savedInstanceState == null) app.shares.receive(intent)
        setContent {
            val container = produceState<AppContainer?>(null, app) {
                value = withContext(Dispatchers.IO) { app.container }
            }.value
            val dynamicColor = container?.prefs?.dynamicColor?.collectAsState()?.value ?: false
            WpisnikTheme(dynamicColor = dynamicColor) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    container?.let { AppNav(it) }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        (application as WpisnikApp).shares.receive(intent)
    }

    // Cold start, recreation and every return to the foreground; the check runs on the process scope.
    override fun onStart() {
        super.onStart()
        (application as WpisnikApp).checkOutbox()
    }
}
