package melox.plugin

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import melox.music.model.SourceId
import melox.music.provider.MusicProviderRegistry
import kotlin.test.*
import org.json.JSONObject

class PluginPackagedFixtureTest {
    @Test fun packagedArchiveInstallsEnablesAndRunsThroughProductionWorkerBundle() = runBlocking {
        org.junit.Assume.assumeTrue(com.sun.jna.Platform.isWindows())
        val root = File("build/pf-${UUID.randomUUID().toString().take(8)}").absoluteFile
        val storageRoot = Files.createTempDirectory("packaged-fixture-storage").toFile()
        val source = requireNotNull(SourceId.parse("plugin:example.packaged"))
        val manifest = JSONObject().put("id", "example.packaged").put("name", "Packaged").put("version", "1.0.0")
            .put("apiVersion", 1).put("entry", "index.js").put("capabilities", listOf("search")).toString()
        val script = "globalThis.meloxPlugin={search:(query,page,pageSize)=>({items:[],page,pageSize,hasMore:false})};"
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
            assertEquals(PluginManager.Status.Enabled, manager.plugins.value[source]?.status)
            manager.disable(source)
            assertNull(registry[source])
        } finally { manager.close(); storageRoot.deleteRecursively(); root.deleteRecursively() }
    }
}
