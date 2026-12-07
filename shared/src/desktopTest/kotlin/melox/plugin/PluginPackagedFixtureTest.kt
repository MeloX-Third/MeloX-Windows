package melox.plugin

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import melox.music.model.MusicResourceId
import melox.music.model.SourceId
import melox.music.provider.MusicProviderRegistry
import kotlin.test.*
import org.json.JSONObject

class PluginPackagedFixtureTest {
    @Test fun packagedArchiveInstallsEnablesAndRunsThroughProductionWorkerBundle() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue(com.sun.jna.Platform.isWindows())
        val root = File("build/pf-${UUID.randomUUID().toString().take(8)}").absoluteFile
        val storageRoot = Files.createTempDirectory("packaged-fixture-storage").toFile()
        val source = requireNotNull(SourceId.parse("plugin:example.packaged"))
        val manifest = JSONObject().put("id", "example.packaged").put("name", "Packaged").put("version", "1.0.0")
            .put("apiVersion", 1).put("entry", "index.js").put("capabilities", listOf("search", "ui"))
            .put("contributions", listOf(mapOf("id" to "trackTools", "title" to "Track tools", "slot" to "songMenu"))).toString()
        val script = """
            globalThis.meloxPlugin = {
              search: (query, page, pageSize) => ({items: [], page, pageSize, hasMore: false}),
              uiPage: ({entry, page, index, query, scope}) => ({
                template: "settings", title: [entry, page, index, query, scope.type, scope.id].join("/"),
                controls: [{id: "save", type: "button", label: "Save"}],
                tracks: [{id: "track-1", title: "Fixture track", artists: [{name: "Fixture artist"}]}]
              }),
              uiAction: ({control, value}) => ({message: control + ":" + value.join(","), refresh: false})
            };
        """.trimIndent()
        val archive = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                mapOf("manifest.json" to manifest, "index.js" to script).forEach { (name, text) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
                }
            }
        }.toByteArray()
        val entries = requireNotNull(System.getProperty("melox.test.workerClasspath")).split(File.pathSeparator).map(::File)
        val jars = entries.filter { it.isFile && (it.name.startsWith("kotlin-stdlib") || it.name.startsWith("json-") || it.name.startsWith("javet")) }
        val runtimeHome = File(System.getProperty("melox.test.workerJavaHome", System.getProperty("java.home")))
        val packagedApp = System.getProperty("melox.test.workerAppDirectory")?.let(::File)
        val workerClasspath = if (packagedApp == null) jars + File("build/classes/kotlin/desktop/main").absoluteFile
            else packagedApp.listFiles().orEmpty().filter { it.isFile && it.extension == "jar" }.also {
                assertTrue(it.isNotEmpty(), "Packaged app must contain application JARs")
            }
        val launcher = WindowsPluginWorkerBundle.prepare(File(root, "bundle"), runtimeHome, workerClasspath)
        val registry = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()))
        val factory = PluginProcessProviderFactory { plugin, _ ->
            PluginProcessRuntime(plugin, launcher,
                { token, current -> PluginHostCalls(token, PluginHttpBroker(plugin.manifest), PluginStorage(source, base = storageRoot), current) })
        }
        val manager = PluginManager(PluginPackageStore(File(root, "store")), registry, factory)
        try {
            assertEquals(source, manager.install(archive).sourceId)
            assertNull(registry[source])
            manager.enable(source)
            val provider = assertNotNull(registry[source])
            assertTrue((provider as PluginMusicProvider).searchSongs("fixture", 1, 30).items.isEmpty())
            val enabled = manager.plugins.value.getValue(source)
            val request = PluginUiRequest(enabled.manifest.contributions.single(), "detail", 2, "view",
                MusicResourceId(source, "requested"))
            val page = manager.uiPage(enabled, request)
            assertEquals("trackTools/detail/2/view/track/requested", page.content.getString("title"))
            assertEquals(MusicResourceId(source, "track-1"), page.tracks.single().id)
            assertEquals(PluginUiActionResult("save:a,b", false), manager.uiAction(enabled, request, "save", listOf("a", "b")))
            assertFailsWith<IllegalArgumentException> {
                manager.uiPage(enabled, request.copy(resource = MusicResourceId(SourceId.parse("plugin:example.other")!!, "requested")))
            }
            manager.disable(source)
            assertNull(registry[source])
            assertFailsWith<IllegalStateException> { manager.uiPage(enabled, request) }
        } finally { manager.close(); storageRoot.deleteRecursively(); root.deleteRecursively() }
    }
}
