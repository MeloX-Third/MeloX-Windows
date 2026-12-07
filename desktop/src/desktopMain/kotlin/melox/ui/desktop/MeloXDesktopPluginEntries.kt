package melox.ui.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import melox.music.model.MusicResourceId
import melox.music.model.SourceId
import melox.plugin.DesktopPluginRuntime
import melox.plugin.PluginManager
import melox.plugin.PluginUiEntry
import melox.plugin.PluginUiRequest
import melox.plugin.PluginUiSlot
import melox.ui.screens.PluginContributionDialog

internal data class DesktopPluginEntry(val state: PluginManager.State, val entry: PluginUiEntry) {
    val label: String get() = "${entry.title} · ${state.manifest.name}"
}

@Composable
internal fun rememberDesktopPluginEntries(
    manager: PluginManager,
    slot: PluginUiSlot,
    owner: SourceId? = null,
    resource: MusicResourceId? = null,
): List<DesktopPluginEntry> {
    val states by manager.plugins.collectAsState()
    return remember(states, slot, owner, resource) { desktopPluginEntries(states.values, slot, owner, resource) }
}

internal fun desktopPluginEntries(
    states: Collection<PluginManager.State>,
    slot: PluginUiSlot,
    owner: SourceId? = null,
    resource: MusicResourceId? = null,
): List<DesktopPluginEntry> {
    if ((slot.contextType == null) != (resource == null)) return emptyList()
    if (resource != null && owner != null && resource.sourceId != owner) return emptyList()
    val sourceId = resource?.sourceId ?: owner
    return states.asSequence()
        .filter { it.status == PluginManager.Status.Enabled && (sourceId == null || it.manifest.sourceId == sourceId) }
        .flatMap { state -> state.manifest.contributions.asSequence().filter { it.slot == slot }.map { DesktopPluginEntry(state, it) } }
        .sortedWith(compareBy({ it.state.manifest.name }, { it.entry.title }, { it.state.manifest.sourceId.value }, { it.entry.id }))
        .toList()
}

/** Desktop toolbar accessory, emitted only when at least one enabled plugin owns an entry. */
@Composable
internal fun DesktopPluginEntries(
    slot: PluginUiSlot,
    modifier: Modifier = Modifier,
    owner: SourceId? = null,
    resource: MusicResourceId? = null,
    query: String = "",
    manager: PluginManager? = null,
) {
    if (resource?.sourceId?.builtIn != null || owner?.builtIn != null || (slot.contextType != null && resource == null)) return
    val lifecycle = manager ?: remember { DesktopPluginRuntime.manager() }
    val entries = rememberDesktopPluginEntries(lifecycle, slot, owner, resource)
    var choosing by remember(lifecycle, slot, owner, resource) { mutableStateOf(false) }
    var opened by remember(lifecycle, slot, owner, resource) { mutableStateOf<Pair<DesktopPluginEntry, PluginUiRequest>?>(null) }

    fun open(target: DesktopPluginEntry) {
        choosing = false
        opened = target to PluginUiRequest(target.entry, query = query.take(1024), resource = resource)
    }

    if (entries.isNotEmpty()) DesktopSettingsButton(desktopPlatformString("plugin_extensions"),
        modifier.testTag("desktop-plugin-slot:${slot.wire}")) {
        if (entries.size == 1) open(entries.single()) else choosing = true
    }
    if (choosing && entries.isNotEmpty()) Dialog(onDismissRequest = { choosing = false },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.width(360.dp).testTag("desktop-plugin-chooser"), shape = RoundedCornerShape(10.dp)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(desktopPlatformString("plugin_extensions"), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Column(Modifier.heightIn(max = 320.dp).desktopVerticalScroll(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    entries.forEach { target ->
                        DesktopSettingsButton(target.label,
                            Modifier.fillMaxWidth().testTag("desktop-plugin-entry:${target.state.manifest.sourceId.value}:${target.entry.id}")) {
                            open(target)
                        }
                    }
                }
                Box(Modifier.align(Alignment.End)) {
                    DesktopDialogButton("ui.common.cancel") { choosing = false }
                }
            }
        }
    }
    if (entries.isEmpty() && choosing) LaunchedEffect(Unit) { choosing = false }
    opened?.let { (target, request) ->
        key(target, request) {
            PluginContributionDialog(lifecycle, target.state, request) { opened = null }
        }
    }
}
