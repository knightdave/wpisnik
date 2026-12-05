package pl.rycerz.wpisnik.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.Button
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.AppContainer
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.ui.setup.AddSiteScreen
import pl.rycerz.wpisnik.ui.setup.AddSiteViewModel

sealed interface Route {
    data object AddSite : Route
    data object Repair : Route
    data object Home : Route
    data class Folders(val ready: ConnectOutcome.Ready? = null) : Route
    data object NewPost : Route
    data object Settings : Route
}

/** An activity's in-memory back stack. Access and mutate it on the main thread. */
class NavState(start: Route, private val onPop: (Route) -> Unit = {}) {
    private class Entry(val route: Route) {
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        var returned = false
    }

    private var stack by mutableStateOf(listOf(Entry(start)))
    val top: Route get() = stack.last().route
    val topOwner: ViewModelStoreOwner get() = stack.last().owner
    internal val canGoBack: Boolean get() = stack.size > 1

    fun go(route: Route) {
        stack = stack + Entry(route)
    }

    fun back(): Boolean {
        if (!canGoBack) return false
        val removed = stack.last()
        stack[stack.lastIndex - 1].returned = true
        stack = stack.dropLast(1)
        dispose(removed)
        return true
    }

    fun replaceAll(route: Route) {
        val removed = stack
        stack = listOf(Entry(route))
        removed.asReversed().forEach(::dispose)
    }

    /** Called by the activity-scoped holder when this stack is no longer in use. */
    fun clear() {
        val removed = stack
        stack = emptyList()
        removed.asReversed().forEach(::dispose)
    }

    internal fun isTop(owner: ViewModelStoreOwner): Boolean = stack.lastOrNull()?.owner === owner

    /** Consume a return once for the current entry, including across activity recreation. */
    internal fun consumeReturn(owner: ViewModelStoreOwner): Boolean {
        val entry = stack.lastOrNull() ?: return false
        if (entry.owner !== owner || !entry.returned) return false
        entry.returned = false
        return true
    }

    private fun dispose(entry: Entry) {
        entry.owner.viewModelStore.clear()
        onPop(entry.route)
    }
}

class NavHolder : ViewModel() {
    var nav: NavState? = null

    override fun onCleared() {
        val previous = nav
        nav = null
        previous?.clear()
    }
}

fun guard(top: Route, hasSite: Boolean): Route = when (top) {
    Route.AddSite -> top
    is Route.Folders -> if (top.ready != null || hasSite) top else Route.AddSite
    Route.Repair, Route.Home, Route.NewPost, Route.Settings -> if (hasSite) top else Route.AddSite
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun AppNav(container: AppContainer) {
    val holder = viewModel<NavHolder>()
    val hasSite by container.siteStore.hasSite.collectAsState()
    val nav = holder.nav ?: NavState(if (hasSite) Route.Home else Route.AddSite)
        .also { holder.nav = it }
    val route = nav.top
    val owner = nav.topOwner
    val allowed = guard(route, hasSite)
    LaunchedEffect(nav, owner, allowed) {
        if (allowed != route && nav.isTop(owner)) nav.replaceAll(allowed)
    }
    BackHandler(enabled = nav.canGoBack) { nav.back() }

    Scaffold(
        modifier = Modifier.fillMaxSize().semantics { testTagsAsResourceId = true },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        if (allowed == route) {
            key(owner) {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                    val name = routeName(route)
                    Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).testTag("route-$name")) {
                        when (route) {
                            Route.AddSite, Route.Repair -> SetupRoute(container, nav, owner, repair = route == Route.Repair)
                            else -> Column {
                                Text(name)
                                if (route == Route.Home) {
                                    Button(onClick = { nav.go(Route.Settings) }, modifier = Modifier.testTag("nav-settings")) {
                                        Text(routeName(Route.Settings))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupRoute(container: AppContainer, nav: NavState, owner: ViewModelStoreOwner, repair: Boolean) {
    val repairSite = if (repair) {
        val stored by produceState<Site?>(null, container, owner) {
            value = withContext(Dispatchers.IO) { container.siteStore.load() }
            if (value == null && nav.isTop(owner)) nav.replaceAll(Route.AddSite)
        }
        stored ?: return
    } else null

    val model = viewModel {
        AddSiteViewModel(
            credentials = container.credentials,
            hostKeys = container.hostKeys,
            setup = container::siteSetup,
            onReady = { if (nav.isTop(owner)) nav.go(Route.Folders(it)) },
            repairSite = repairSite,
            repaired = { ready, base ->
                val adopted = nav.isTop(owner) && withContext(Dispatchers.IO) {
                    container.siteStore.update {
                        // The store lock can outlive a Back press. Recheck at the adoption boundary.
                        if (isActive && it.generation == base) {
                            it.copy(generation = ready.generation, resolvedBranch = ready.branch)
                        } else null
                    }
                }
                if (adopted && nav.isTop(owner)) nav.replaceAll(Route.Home)
                adopted
            },
        )
    }
    val state by model.state.collectAsState()
    val context = LocalContext.current
    val clipLabel = stringResource(R.string.app_name)
    AddSiteScreen(
        state = state,
        onBack = if (repair) ({ nav.back() }) else null,
        onAddress = model::onAddress,
        onConnect = model::connect,
        onTrust = model::trust,
        onCancelTrust = model::dismissTrust,
        onCopy = { text ->
            val clip = ClipData.newPlainText(clipLabel, text)
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
        },
        onShare = { publicLine ->
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, publicLine)
            context.startActivity(Intent.createChooser(send, null))
        },
        onNewKey = model::newKey,
        onRetryKey = model::retryKey,
        onOpenSettings = { nav.go(Route.Settings) },
    )
}

private fun routeName(route: Route): String = when (route) {
    Route.AddSite -> "AddSite"
    Route.Repair -> "Repair"
    Route.Home -> "Home"
    is Route.Folders -> "Folders"
    Route.NewPost -> "NewPost"
    Route.Settings -> "Settings"
}
