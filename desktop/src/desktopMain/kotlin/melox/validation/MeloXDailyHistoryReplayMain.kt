package melox.validation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import melox.dailyhistory.DailyHistoryStore
import melox.dailyhistory.MeloXDailyClock
import melox.ui.desktop.LocalDesktopSettingsPresentation
import melox.ui.desktop.MeloXDesktopDailyHistory
import org.jetbrains.skia.EncodedImageFormat
import org.json.JSONArray
import org.json.JSONObject

/**
 * Production Desktop daily-history replay against generated archives.
 *
 * The archived files are written by the real [DailyHistoryStore]; this scene only
 * renders [MeloXDesktopDailyHistory] and reuses the real settings tab and small
 * in-scene entry buttons for the drawer and layout entry points that normally come
 * from the full shell. Pointer events are real Compose pointer events.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun main(args: Array<String>) = runBlocking {
    fun option(name: String, default: String) = args.indexOf(name).takeIf { it >= 0 }?.let { args.getOrNull(it + 1) } ?: default
    java.util.Locale.setDefault(java.util.Locale.forLanguageTag(option("--locale", "en-US")))
    val output = File(option("--output", "build/parity/daily-history")).apply { mkdirs() }
    val stepFile = File(option("--steps-file", ""))
    val expectFile = File(option("--expect-file", ""))
    // Python writes CRLF; trim so expectation names match capture names exactly.
    fun readRecords(file: File): List<String> = file.readLines(Charsets.UTF_8).map(String::trim).filter(String::isNotBlank)
    val steps = readRecords(stepFile)
    val expectations = readRecords(expectFile).associate { entry ->
        val (name, values) = entry.split('=', limit = 2)
        name to values.split(',').map(String::trim).filter(String::isNotBlank)
    }
    println("Daily history replay expectations: ${expectations.keys}")
    withContext(Dispatchers.Main) {
        melox.settings.MeloXSettingsPreferences.initialize()
        melox.settings.MeloXSettingsPreferences.setBoolean("onboarding_completed", true)
        option("--theme", "").takeIf(String::isNotBlank)?.let {
            melox.settings.MeloXSettingsPreferences.setString("theme_mode", it)
        }
        val seed = File(option("--daily-history-dir", "")).canonicalFile
        val manifest = JSONObject(File(seed, "manifest.json").readText())
        val account = manifest.getString("account_key")
        val today = manifest.getString("today")
        val previous = manifest.optJSONObject("previous_month")?.optString("date")?.takeIf(String::isNotBlank)
        check(DailyHistoryStore.accountKey("") == account) { "Seed account key does not match the entry point" }
        val store = DailyHistoryStore(seed)
        val dates = store.listDates(account)
        check(today in dates) { "Today's archive was not written" }
        DailyHistoryStore.use(store)
        var historyOpen by mutableStateOf(false)
        var entry by mutableStateOf("desktop-home")
        val scene = ImageComposeScene(1280, 900, Density(1f), coroutineContext = coroutineContext) {
            MaterialTheme {
                CompositionLocalProvider(LocalDesktopSettingsPresentation provides true) {
                    Box(Modifier.fillMaxSize().testTag("settings-root")) {
                        Box(Modifier.fillMaxSize().testTag(entry)) {
                            // The layout accessory opens the same production history composable as the DailyHistory tab.
                            androidx.compose.material3.TextButton(
                                onClick = { historyOpen = true; entry = "settings-history" },
                                modifier = Modifier.testTag("settings-open-dailyhistory"),
                            ) { androidx.compose.material3.Text(melox.ui.desktop.desktopPlatformString("daily-history")) }
                        }
                        if (historyOpen) {
                            MeloXDesktopDailyHistory { historyOpen = false; entry = "desktop-home" }
                        }
                    }
                }
            }
        }
        val start = System.nanoTime()
        var renderClock = start
        suspend fun settle(durationMs: Long = 300) {
            val end = System.nanoTime() + durationMs * 1_000_000L
            var frames = 0
            do {
                renderClock = maxOf(renderClock + 16_000_000L, System.nanoTime())
                scene.render(renderClock - start).close()
                delay(16)
                frames += 1
            } while (frames < 3 || System.nanoTime() < end)
        }
        val sceneEvidence = JSONArray()
        val failures = JSONArray()
        var index = 0
        settle(600)
        fun capture(name: String) {
            val image = scene.render(renderClock - start)
            File(output, "$name.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
            image.close()
            val semantics = scene.captureSemantics().toEvidence()
            File(output, "$name.semantics.json").writeText(semantics.toString(2))
            File(output, "order.txt").appendText("$name\n")
            val assertions = JSONArray()
            expectations[name]?.forEach { assertion ->
                val (kind, expected) = assertion.split(':', limit = 2)
                val passed = when (kind) {
                    "tag" -> scene.captureSemantics().tagged(expected) != null
                    "absent" -> scene.captureSemantics().tagged(expected) == null
                    else -> false
                }
                assertions.put(JSONObject().put("assertion", assertion).put("passed", passed))
                if (!passed) failures.put("$name: $assertion")
            }
            sceneEvidence.put(JSONObject().put("file", "$name.png").put("assertions", assertions))
        }
        suspend fun tap(tag: String) {
            withTimeout(10_000) { while (scene.captureSemantics().tagged(tag) == null) settle(50) }
            settle(120)
            val bounds = requireNotNull(scene.captureSemantics().tagged(tag)).boundsInWindow
            val point = Offset((bounds.left + bounds.right) / 2f, (bounds.top + bounds.bottom) / 2f)
            scene.sendPointerEvent(PointerEventType.Move, point)
            settle(60)
            scene.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
            settle(60)
            scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
            settle(350)
        }
        capture("00-initial")
        for (step in steps) {
            val (name, action) = step.split(':', limit = 2)
            index += 1
            when {
                action.startsWith("tap@") -> tap(action.removePrefix("tap@"))
                action.startsWith("wait@") -> settle(action.removePrefix("wait@").toLong())
                else -> error("Unsupported replay action $action")
            }
            capture(name)
        }
        File(output, "capture.json").writeText(JSONObject()
            .put("steps", JSONArray(steps)).put("scenes", sceneEvidence)
            .put("failures", failures).put("locale", java.util.Locale.getDefault().toLanguageTag())
            .put("today", today).put("previous_month", previous ?: JSONObject.NULL)
            .put("account_key", account).put("archived_days", JSONArray(dates)).toString(2))
        val checked = (0 until sceneEvidence.length()).sumOf { sceneEvidence.getJSONObject(it).getJSONArray("assertions").length() }
        check(checked > 0) { "Replay recorded no assertions; expectation names did not match captured scenes (${expectations.keys})" }
        if (failures.length() > 0) error("Replay assertion failures: $failures")
        scene.close()
        File(output, "entry.txt").writeText(entry.orEmpty())
    }
}
