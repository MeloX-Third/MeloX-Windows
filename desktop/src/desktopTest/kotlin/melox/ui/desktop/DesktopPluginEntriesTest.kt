package melox.ui.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import melox.music.model.MusicResourceId
import melox.music.model.SourceId
import melox.music.provider.MusicProviderRegistry
import melox.plugin.PluginCapability
import melox.plugin.PluginManager
import melox.plugin.PluginManifest
import melox.plugin.PluginMusicProvider
import melox.plugin.PluginPackageStore
import melox.plugin.PluginUiEntry
import melox.plugin.PluginUiSlot
import melox.validation.captureSemantics
import melox.validation.tagged
import org.json.JSONObject

class DesktopPluginEntriesTest {
    private val source = requireNotNull(SourceId.parse("plugin:example.desktopentry"))
    private val other = requireNotNull(SourceId.parse("plugin:example.other"))

    @Test fun onlyEnabledEntriesForTheSlotAndResourceOwnerAreSelectable() {
        fun state(id: SourceId, status: PluginManager.Status) = PluginManager.State(
            PluginManifest(id, id.value, "1.0.0", 1, "index.js", setOf(PluginCapability.UserInterface), emptySet(),
                contributions = listOf(PluginUiEntry("search", "Search", PluginUiSlot.Search),
                    PluginUiEntry("album", "Album", PluginUiSlot.Album))), status)
        val enabled = state(source, PluginManager.Status.Enabled)
        val foreign = state(other, PluginManager.Status.Enabled)
        val resource = MusicResourceId(source, "album-1")
        val states = listOf(foreign, enabled)
        assertEquals(2, desktopPluginEntries(states, PluginUiSlot.Search).size)
        assertEquals(enabled, desktopPluginEntries(states, PluginUiSlot.Search, owner = source).single().state)
        assertEquals(enabled, desktopPluginEntries(states, PluginUiSlot.Album, resource = resource).single().state)
        assertTrue(desktopPluginEntries(states, PluginUiSlot.Album).isEmpty())
        assertTrue(desktopPluginEntries(states, PluginUiSlot.Album, owner = other, resource = resource).isEmpty())
        assertTrue(desktopPluginEntries(states, PluginUiSlot.Search, resource = resource).isEmpty())
        assertTrue(desktopPluginEntries(listOf(enabled.copy(status = PluginManager.Status.Disabled), foreign),
            PluginUiSlot.Album, resource = resource).isEmpty())
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun desktopPointerOpensContributionAndSubmitsItsScopedAction() = runBlocking {
        val root = Files.createTempDirectory("desktop-plugin-entry").toFile()
        val received = ConcurrentHashMap<String, JSONObject>()
        val manager = PluginManager(PluginPackageStore(root), MusicProviderRegistry(listOf(melox.provider.local.LocalProvider())), { pkg ->
            val provider = PluginMusicProvider(pkg.manifest) { method, args ->
                received[method] = args.getJSONObject(0)
                when (method) {
                    "uiPage" -> """{"template":"detail","title":"Fixture page","controls":[{"id":"save","type":"button","label":"Save fixture"}]}"""
                    "uiAction" -> """{"message":"Saved","refresh":false}"""
                    else -> error("Unexpected method $method")
                }
            }
            PluginManager.LoadedProvider(provider) {}
        })
        try {
            manager.install(fixtureArchive())
            manager.enable(source)
            val scene = ImageComposeScene(720, 540, coroutineContext = coroutineContext) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        DesktopPluginEntries(PluginUiSlot.Album,
                            resource = MusicResourceId(source, "indexed-album/+曲"), manager = manager)
                    }
                }
            }
            try {
                val start = System.nanoTime()
                suspend fun frame() {
                    scene.render(System.nanoTime() - start).close()
                    delay(16)
                }
                suspend fun click(tag: String) {
                    withTimeout(10_000) {
                        do { frame() } while (scene.captureSemantics().tagged(tag) == null)
                    }
                    repeat(5) { frame() }
                    val point = assertNotNull(scene.captureSemantics().tagged(tag), tag).boundsInWindow.center
                    scene.sendPointerEvent(PointerEventType.Move, point)
                    frame()
                    scene.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
                    frame()
                    scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
                }
                scene.render(0).close()
                click("desktop-plugin-slot:album")
                click("plugin-control:save")
                withTimeout(10_000) { while (!received.containsKey("uiAction")) frame() }
                for (method in listOf("uiPage", "uiAction")) {
                    val request = received.getValue(method)
                    assertEquals("album", request.getString("entry"))
                    assertEquals("album", request.getJSONObject("scope").getString("type"))
                    assertEquals("indexed-album/+曲", request.getJSONObject("scope").getString("id"))
                }
                assertEquals("save", received.getValue("uiAction").getString("control"))
            } finally {
                scene.close()
            }
        } finally {
            manager.close()
            root.deleteRecursively()
        }
    }

    private fun fixtureArchive(): ByteArray = ByteArrayOutputStream().apply {
        val manifest = """{"id":"example.desktopentry","name":"Fixture","version":"1.0.0","apiVersion":1,
            "entry":"index.js","capabilities":["ui"],"networkDomains":[],
            "contributions":[{"id":"album","title":"Fixture album action","slot":"album"}]}"""
        ZipOutputStream(this).use { zip ->
            for ((path, text) in mapOf("manifest.json" to manifest, "index.js" to "globalThis.meloxPlugin = {};")) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()
}
