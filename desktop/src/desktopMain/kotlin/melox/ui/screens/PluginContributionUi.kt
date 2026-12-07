package melox.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import melox.music.model.TrackAvailability
import melox.playback.ProviderPlaybackCommands
import melox.plugin.*
import org.json.JSONObject

@Composable
internal fun PluginContributionDialog(
    manager: PluginManager,
    state: PluginManager.State,
    initialRequest: PluginUiRequest,
    onDismiss: () -> Unit,
) {
    val states by manager.plugins.collectAsState()
    if (states[state.manifest.sourceId] !== state) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    var stack by remember { mutableStateOf(listOf(initialRequest.page)) }
    var index by remember { mutableIntStateOf(initialRequest.index) }
    var query by remember { mutableStateOf(initialRequest.query) }
    var revision by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<PluginUiPage?>(null) }
    var loadingError by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val request = initialRequest.copy(page = stack.last(), index = index, query = query)

    fun reload() {
        loadingError = null
        page = null
        revision++
    }

    fun back() {
        if (stack.size == 1) onDismiss() else {
            stack = stack.dropLast(1)
            index = 1
            message = null
            reload()
        }
    }

    suspend fun submit(control: String, value: Any? = null) {
        try {
            val result = manager.uiAction(state, request, control, value)
            message = result.message
            if (result.refresh) reload()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            message = PluginErrors.describe(failure)
        } finally {
            working = false
        }
    }

    LaunchedEffect(state, request, revision) {
        try {
            page = manager.uiPage(state, request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            loadingError = PluginErrors.describe(failure)
        }
    }

    val loaded = page
    val content = loaded?.content
    LaunchedEffect(state, request, loaded) {
        val pollMs = content?.optLong("pollIntervalMs") ?: return@LaunchedEffect
        if (pollMs !in 1500L..10000L) return@LaunchedEffect
        val control = content.optString("pollControl").takeIf(String::isNotBlank)
        while (page === loaded) {
            delay(pollMs)
            if (working || page !== loaded) continue
            if (control == null) reload() else {
                working = true
                submit(control)
            }
        }
    }

    AlertDialog(
        modifier = Modifier.testTag("plugin-contribution-dialog"),
        onDismissRequest = { if (!working) back() },
        title = { Text(content?.getString("title") ?: initialRequest.entry.title) },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.manifest.name, style = MaterialTheme.typography.labelMedium)
                message?.let { Text(it) }
                val error = loadingError
                if (error != null) {
                    Text(error, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = ::reload) { Text("重试") }
                } else if (loaded == null || content == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    if (content.getString("template") == "search") {
                        var draft by remember(query) { mutableStateOf(query) }
                        OutlinedTextField(draft, { draft = it.take(1024) }, singleLine = true,
                            enabled = !working, label = { Text("搜索") })
                        TextButton(enabled = !working, onClick = { query = draft; index = 1; reload() }) { Text("搜索") }
                    }
                    val playable = loaded.tracks.filter {
                        it.availability in setOf(TrackAvailability.Unknown, TrackAvailability.Playable, TrackAvailability.PreviewOnly)
                    }
                    loaded.tracks.forEach { track ->
                        TextButton(enabled = !working && PluginCapability.Playback in state.manifest.capabilities && track in playable,
                            onClick = { ProviderPlaybackCommands.playQueue(playable, track.id) }) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(track.artistText, style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    val rows = content.getJSONArray("controls")
                    repeat(rows.length()) { rowIndex ->
                        val row = rows.getJSONObject(rowIndex)
                        val id = row.getString("id")
                        key(loaded, id) {
                            PluginContributionControl(row, !working, onLink = { target ->
                                if (stack.size < 12) {
                                    stack = stack + target
                                    index = 1
                                    message = null
                                    reload()
                                }
                            }) { value ->
                                if (!working) {
                                    working = true
                                    message = null
                                    scope.launch { submit(id, value) }
                                }
                            }
                        }
                    }
                    val hasMore = content.optBoolean("hasMore")
                    if (index > 1 || hasMore) Row {
                        TextButton(enabled = !working && index > 1, onClick = { index--; reload() }) { Text("上一页") }
                        TextButton(enabled = !working && hasMore && index < 10000,
                            onClick = { index++; reload() }) { Text("下一页") }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !working, onClick = ::back) { Text(if (stack.size == 1) "关闭" else "返回") } },
    )
}

@Composable
private fun PluginContributionControl(row: JSONObject, available: Boolean, onLink: (String) -> Unit, submit: (Any?) -> Unit) {
    val enabled = available && !row.optBoolean("disabled")
    val label = row.getString("label")
    val type = row.getString("type")
    when (type) {
        "toggle" -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f))
            Switch(row.getBoolean("value"), { submit(it) }, enabled = enabled)
        }
        "singleChoice", "multiChoice" -> {
            Text(label)
            val multiple = type == "multiChoice"
            val selected = if (multiple) row.getJSONArray("value").let { array ->
                List(array.length(), array::getString).toSet()
            } else setOf(row.getString("value"))
            val options = row.getJSONArray("options")
            repeat(options.length()) { index ->
                val option = options.getJSONObject(index)
                val id = option.getString("id")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (multiple) Checkbox(id in selected, { checked ->
                        submit((if (checked) selected + id else selected - id).toList())
                    }, enabled = enabled)
                    else RadioButton(id in selected, { submit(id) }, enabled = enabled)
                    Text(option.getString("label"))
                }
            }
        }
        "slider" -> {
            Text(label)
            var level by remember(row) { mutableFloatStateOf(row.getDouble("value").toFloat()) }
            Slider(level, { level = it }, enabled = enabled,
                valueRange = row.getDouble("min").toFloat()..row.getDouble("max").toFloat(),
                onValueChangeFinished = { submit(level.toDouble()) })
        }
        "number", "text", "secret", "url" -> {
            var draft by remember(row) { mutableStateOf(row.optString("value")) }
            val number = draft.toDoubleOrNull()?.takeIf { it.isFinite() && it in -1e9..1e9 }
            val valid = when (type) {
                "number" -> number != null
                "url" -> runCatching { java.net.URI(draft) }.getOrNull()?.let {
                    it.scheme in setOf("http", "https") && it.host != null && it.rawUserInfo == null
                } == true
                "secret" -> draft.isNotEmpty()
                else -> true
            }
            OutlinedTextField(draft, { draft = it.take(2048) }, label = { Text(label) }, singleLine = true, enabled = enabled,
                visualTransformation = if (type == "secret") PasswordVisualTransformation() else VisualTransformation.None)
            TextButton(enabled = enabled && valid, onClick = {
                submit(if (type == "number") number else draft)
                if (type == "secret") draft = ""
            }) { Text("保存") }
        }
        "button" -> Button(onClick = { submit(null) }, modifier = Modifier.testTag("plugin-control:${row.getString("id")}"),
            enabled = enabled) { Text(label) }
        "link" -> TextButton(onClick = { onLink(row.getString("target")) }, enabled = enabled) { Text(label) }
        "status" -> {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Text(row.getString("value"))
        }
        "qr" -> {
            Text(label)
            val data = row.getString("value")
            val matrix = remember(data) {
                runCatching { QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, 0, 0,
                    mapOf(EncodeHintType.CHARACTER_SET to "UTF-8")) }.getOrNull()
            }
            if (matrix != null) Canvas(Modifier.size(180.dp)) {
                drawRect(Color.White)
                val unit = size.width / matrix.width
                for (y in 0 until matrix.height) for (x in 0 until matrix.width) if (matrix[x, y]) {
                    drawRect(Color.Black, Offset(x * unit, y * unit), Size(unit + .3f, unit + .3f))
                }
            }
        }
    }
    if (row.has("description")) Text(row.getString("description"), style = MaterialTheme.typography.bodySmall)
}
