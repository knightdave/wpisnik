package pl.rycerz.wpisnik.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.parts.BarTitle
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons
import pl.rycerz.wpisnik.ui.parts.WpisnikMenu
import pl.rycerz.wpisnik.ui.theme.DarkPalette
import pl.rycerz.wpisnik.ui.theme.LightPalette

// Use the reader's paper and ink only with the built-in palettes. Leave wallpaper colors intact.
@Composable
internal fun homeColors(): ColorScheme {
    val scheme = MaterialTheme.colorScheme
    return remember(scheme) {
        when (scheme) {
            LightPalette -> scheme.copy(
                background = Color(0xfffafbf8), surface = Color(0xfffafbf8),
                onBackground = Color(0xff151b19), onSurface = Color(0xff151b19),
                onSurfaceVariant = Color(0xff475652), outlineVariant = Color(0xffdce4df),
                surfaceContainer = Color(0xffeff4f1), primary = Color(0xff08685f),
                primaryContainer = Color(0xffc7e9e1), onPrimaryContainer = Color(0xff073c38),
            )
            DarkPalette -> scheme.copy(
                background = Color(0xff101513), surface = Color(0xff101513),
                onBackground = Color(0xffe6ece9), onSurface = Color(0xffe6ece9),
                onSurfaceVariant = Color(0xffb7c5c0), outlineVariant = Color(0xff303b37),
                surfaceContainer = Color(0xff1b2220), primary = Color(0xff90d5c9),
                primaryContainer = Color(0xff15534c), onPrimaryContainer = Color(0xffc7f5eb),
            )
            else -> scheme
        }
    }
}

@Composable
internal fun HomeTheme(content: @Composable () -> Unit) {
    val type = MaterialTheme.typography
    MaterialTheme(
        colorScheme = homeColors(),
        typography = type.copy(titleLarge = type.titleLarge.copy(fontWeight = FontWeight.Normal, lineHeight = 26.sp)),
        content = content,
    )
}

@Composable
internal fun SiteTitle(site: String, phone: Boolean, folders: List<String>, selected: String?, choose: (String?) -> Unit) {
    if (phone) {
        BarTitle(stringResource(R.string.home_on_phone), Modifier.semantics { heading() })
        return
    }
    val switchable = folders.size > 1
    var open by remember(folders) { mutableStateOf(false) }
    val label = stringResource(R.string.home_all_folders)
    val switch = if (switchable) {
        Modifier.clickable(role = Role.Button) { open = true }
            .semantics { stateDescription = selected?.ifEmpty { "/" } ?: label }
    } else Modifier
    Box {
        Row(
            Modifier.heightIn(min = 48.dp).then(switch),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                Icon(WpisnikIcons.MarkSun, null, Modifier.requiredSize(44.dp), tint = Color(0xffff974f))
                Icon(WpisnikIcons.MarkLines, null, Modifier.requiredSize(44.dp), tint = MaterialTheme.colorScheme.primary)
            }
            BarTitle(site, Modifier.weight(1f, fill = false))
            if (switchable) Icon(WpisnikIcons.ChevronDown, null, Modifier.size(20.dp))
        }
        if (switchable) WpisnikMenu(expanded = open, onDismiss = { open = false }) {
            for (path in listOf(null) + folders) {
                DropdownMenuItem(
                    modifier = Modifier.semantics { this.selected = path == selected },
                    text = { Text(path?.ifEmpty { "/" } ?: label) },
                    trailingIcon = { if (path == selected) Icon(WpisnikIcons.Check, null) },
                    onClick = {
                        open = false
                        choose(path)
                    },
                )
            }
        }
    }
}

@Composable
private fun NavigationLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text, modifier, style = MaterialTheme.typography.labelMedium,
        maxLines = 1,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        autoSize = TextAutoSize.StepBased(minFontSize = 7.sp, maxFontSize = 12.sp, stepSize = 1.sp),
    )
}

private val house = homeIcon("Home", "M3 10L12 3L21 10V21H15V14H9V21H3Z")
private val tray = homeIcon("Phone", "M2 14L6 4H18L22 14V20H2ZM2 14H8L10 17H14L16 14H22")
private val writeIcon = homeIcon("Write", "M12 4H6Q3 4 3 7V18Q3 21 6 21H17Q20 21 20 18V12M9 15L10 11L19 2L22 5L13 14Z")
private val next = homeIcon("Next", "M9 6L15 12L9 18", autoMirror = true)

@Composable
internal fun WriteButton(write: () -> Unit) {
    FloatingActionButton(
        onClick = write,
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    ) {
        Icon(writeIcon, stringResource(R.string.new_post))
    }
}

@Composable
internal fun HomeNavigation(
    searching: Boolean, phone: Boolean, count: Int, failures: Int, docked: Boolean,
    home: () -> Unit, search: () -> Unit, queue: () -> Unit, write: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val itemColors = NavigationBarItemDefaults.colors(
        indicatorColor = colors.primaryContainer, selectedIconColor = colors.onPrimaryContainer,
        selectedTextColor = colors.primary,
    )
    NavigationBar(containerColor = colors.surfaceContainer, tonalElevation = 0.dp) {
        NavigationBarItem(
            selected = !searching && !phone, onClick = home, colors = itemColors,
            modifier = Modifier.testTag("nav-home"),
            icon = { Icon(house, null) },
            label = { NavigationLabel(stringResource(R.string.home_timeline)) },
        )
        val searchLabel = stringResource(R.string.home_search)
        NavigationBarItem(
            selected = searching, onClick = search, colors = itemColors,
            modifier = Modifier.semantics { contentDescription = searchLabel },
            icon = { Icon(SearchIcon, null) },
            label = { NavigationLabel(searchLabel, Modifier.clearAndSetSemantics {}) },
        )
        val description = when {
            count == 0 -> null
            else -> stringResource(R.string.home_phone_count, count) + if (failures == 0) "" else
                ", " + stringResource(R.string.home_attention_count, failures)
        }
        NavigationBarItem(
            selected = phone && !searching, onClick = queue, colors = itemColors,
            modifier = Modifier.testTag("nav-phone").semantics { if (description != null) stateDescription = description },
            icon = {
                BadgedBox(badge = {
                    if (count > 0) Badge(
                        modifier = Modifier.testTag("phone-count").clearAndSetSemantics {},
                        containerColor = if (failures > 0) colors.error else colors.primary,
                    ) { Text(count.toString()) }
                }) { Icon(tray, null) }
            },
            label = { NavigationLabel(stringResource(R.string.home_phone_tab)) },
        )
        if (docked) Box(Modifier.padding(end = 8.dp)) { WriteButton(write) }
    }
}

@Composable
internal fun AttentionBanner(failures: List<OnPhoneRow>, unreadable: Int, show: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val only = failures.singleOrNull()?.takeIf { unreadable == 0 }
    val cause = when {
        only != null -> stringResource(only.chipLabel)
        failures.isEmpty() -> pluralStringResource(R.plurals.home_unreadable, unreadable, unreadable)
        else -> stringResource(R.string.home_attention_count, failures.size + unreadable)
    }
    Row(
        Modifier.testTag("home-attention").fillMaxWidth().background(colors.errorContainer).clickable(onClick = show)
            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(WpisnikIcons.Problem, null, Modifier.size(20.dp), tint = colors.onErrorContainer)
        Column(Modifier.weight(1f)) {
            Text(cause, style = MaterialTheme.typography.titleSmall, color = colors.onErrorContainer)
            if (only != null) Text(only.text.ifBlank {
                pluralStringResource(R.plurals.home_photos, only.photoCount, only.photoCount)
            }, style = MaterialTheme.typography.bodyMedium,
                color = colors.onErrorContainer, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(next, null, tint = colors.onErrorContainer)
    }
}
