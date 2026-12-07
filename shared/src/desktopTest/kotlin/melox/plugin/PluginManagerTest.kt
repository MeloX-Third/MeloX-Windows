package melox.plugin

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import melox.music.model.*
import melox.music.provider.*
import org.json.JSONObject
import kotlin.test.*

class PluginManagerTest {
    @Test fun failedEnablePersistenceClosesCandidateAndFailedDisableRetainsRunningProvider() {
        val root = Files.createTempDirectory("manager-persistence").toFile()
        val store = PluginPackageStore(root)
        var failWrite = false
        val repository = object : PluginRepository by store {
            override fun setEnabledSources(sources: Set<SourceId>) {
                if (failWrite) throw java.io.IOException("fixture persistence failure")
                store.setEnabledSources(sources)
            }
        }
        val registry = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()))
        var closes = 0
        val manager = PluginManager(repository, registry, PluginManager.ProviderFactory {
            PluginManager.LoadedProvider(object : MusicProvider {
                override val sourceId = this@PluginManagerTest.source
                override val displayName = "Test"
                override val capabilities = emptySet<MusicCapability>()
            }, Closeable { closes++ })
        })
        try {
            manager.install(archive("1.0.0"))
            failWrite = true
            assertFailsWith<java.io.IOException> { manager.enable(source) }
            assertNull(registry[source])
            assertEquals(1, closes)
            assertTrue(store.enabledSources().isEmpty())
            failWrite = false
            manager.enable(source)
            val running = assertNotNull(registry[source])
            failWrite = true
            assertFailsWith<java.io.IOException> { manager.disable(source) }
            assertSame(running, registry[source])
            assertEquals(PluginManager.Status.Enabled, manager.plugins.value[source]?.status)
            assertEquals(1, closes)
            assertEquals(setOf(source), store.enabledSources())
            failWrite = false
            manager.disable(source)
            assertNull(registry[source])
            assertEquals(2, closes)
        } finally { manager.close(); root.deleteRecursively() }
    }

    private val source = SourceId.parse("plugin:example.manager")!!
    private fun archive(version: String, domain: String? = null, ui: Boolean = false) = ByteArrayOutputStream().apply {
        val manifest = org.json.JSONObject().put("id", "example.manager").put("name", "Manager").put("version", version)
            .put("apiVersion", 1).put("entry", "index.js").put("capabilities", if (ui) listOf("ui") else emptyList<String>())
            .put("networkDomains", listOfNotNull(domain))
        if (ui) manifest.put("contributions", listOf(mapOf("id" to "settings", "title" to "Settings", "slot" to "pluginDetails")))
        ZipOutputStream(this).use { zip -> mapOf("manifest.json" to manifest.toString(), "index.js" to "globalThis.meloxPlugin={};").forEach { (name, text) ->
            zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
        } }
    }.toByteArray()

    @Test fun uiDiscardsResultsFromReplacedProviderAndRejectsStaleDialogs() = runBlocking {
        val root = Files.createTempDirectory("manager-ui").toFile()
        val started = CompletableDeferred<JSONObject>()
        val resume = CompletableDeferred<Unit>()
        val registry = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()))
        val manager = PluginManager(PluginPackageStore(root), registry, PluginManager.ProviderFactory { plugin ->
            val provider = PluginMusicProvider(plugin.manifest, PluginInvoker { method, args ->
                assertEquals("uiPage", method)
                started.complete(args.getJSONObject(0))
                resume.await()
                """{"title":"Settings","template":"settings","controls":[]}"""
            })
            PluginManager.LoadedProvider(provider, Closeable {})
        })
        try {
            manager.install(archive("1.0.0", ui = true))
            manager.enable(source)
            val initial = manager.plugins.value.getValue(source)
            val request = PluginUiRequest(initial.manifest.contributions.single())
            val pending = async { assertFailsWith<IllegalStateException> { manager.uiPage(initial, request) } }
            try {
                assertFalse(started.await().has("scope"))
                manager.accountChanged(source)
            } finally { resume.complete(Unit) }
            assertEquals("CANCELLED", pending.await().message)
            assertEquals("SOURCE_UNAVAILABLE", assertFailsWith<IllegalStateException> { manager.uiPage(initial, request) }.message)
            val current = manager.plugins.value.getValue(source)
            assertNotEquals(initial, current)
            assertEquals("Settings", manager.uiPage(current, request).content.getString("title"))
        } finally { manager.close(); root.deleteRecursively() }
    }

    @Test fun installedDisabledThenSharedEnableUpdateRestoreDisableAndUninstall() {
        val root = Files.createTempDirectory("manager").toFile()
        val dynamic = DynamicMusicProviders()
        val ui = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()), dynamic)
        val playback = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()), dynamic)
        val store = PluginPackageStore(root)
        var closed = 0
        val factory = PluginManager.ProviderFactory { plugin ->
            PluginManager.LoadedProvider(object : MusicProvider {
                override val sourceId = plugin.manifest.sourceId
                override val displayName = plugin.manifest.version
                override val capabilities = emptySet<MusicCapability>()
            }, Closeable { closed++ })
        }
        val manager = PluginManager(store, ui, factory)
        try {
            manager.install(archive("1.0.0"))
            assertNull(playback[source])
            manager.enable(source)
            assertSame(ui[source], playback[source])
            manager.update(source, archive("1.1.0"))
            assertEquals("1.1.0", playback[source]?.displayName)
            assertEquals(1, closed)
            manager.close()
            assertNull(playback[source])
            assertEquals(setOf(source), store.enabledSources())
            PluginManager(store, ui, factory).use { restored ->
                restored.restore()
                assertNotNull(playback[source])
                restored.disable(source)
                assertNull(playback[source])
                assertTrue(store.enabledSources().isEmpty())
                restored.uninstall(source)
                assertNull(store.read(source))
            }
        } finally { manager.close(); root.deleteRecursively() }
    }

    @Test fun diagnosticsSurviveDisableAndCorruptionCanBeClearedWithoutLoadingRuntime() {
        val root = Files.createTempDirectory("manager-diagnostics").toFile()
        val registry = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()))
        var failedRead = false
        var erased = 0
        val manager = PluginManager(PluginPackageStore(root), registry,
            PluginManager.ProviderFactory { error("must remain disabled") },
            readPersistentDiagnostics = { checked ->
                assertEquals(source, checked)
                check(!failedRead) { "private-file-content" }
                listOf("host event")
            }, erasePersistentDiagnostics = { checked -> assertEquals(source, checked); erased++; failedRead = false })
        try {
            manager.install(archive("1.0.0"))
            assertTrue(manager.diagnostics(source).contains("host event"))
            assertTrue(manager.diagnostics(source).contains("运行时未加载"))
            failedRead = true
            val damaged = manager.diagnostics(source)
            assertTrue(damaged.any { "原文件已保留" in it })
            assertFalse(damaged.any { "private-file-content" in it })
            manager.clearDiagnostics(source)
            assertEquals(1, erased)
            assertTrue(manager.diagnostics(source).contains("host event"))
            manager.uninstall(source)
            assertEquals(2, erased)
            assertTrue(manager.diagnostics(source).single().startsWith("插件未安装"))
        } finally { manager.close(); root.deleteRecursively() }
    }

    @Test fun rejectedPermissionAndPreparationLeaveRunningProviderAndOldPackageIntact() {
        val root = Files.createTempDirectory("manager-update").toFile()
        val registry = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()))
        val store = PluginPackageStore(root)
        var preparations = 0
        val manager = PluginManager(store, registry, PluginManager.ProviderFactory { plugin ->
            preparations++
            check(plugin.manifest.version != "3.0.0")
            PluginManager.LoadedProvider(object : MusicProvider {
                override val sourceId = this@PluginManagerTest.source
                override val displayName = "Test"
                override val capabilities = emptySet<MusicCapability>()
            }, Closeable {})
        })
        try {
            manager.install(archive("1.0.0")); manager.enable(source)
            val original = registry[source]
            val next = archive("2.0.0", "example.com")
            assertFails { manager.update(source, next) }
            assertEquals(1, preparations)
            assertSame(original, registry[source])
            assertEquals("1.0.0", store.read(source)?.manifest?.version)
            manager.update(source, next, PluginArchiveReader.read(next).manifest)
            val updated = registry[source]
            assertFails { manager.update(source, archive("3.0.0")) }
            assertSame(updated, registry[source])
            assertEquals("2.0.0", store.read(source)?.manifest?.version)
        } finally { manager.close(); root.deleteRecursively() }
    }

    @Test fun oauthCommitPreservesClaimedLoginWhileOrdinaryAccountChangesCancelIt() {
        val root = Files.createTempDirectory("manager-oauth").toFile()
        val registry = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()))
        var cancelled = 0
        val manager = PluginManager(PluginPackageStore(root), registry, PluginManager.ProviderFactory {
            PluginManager.LoadedProvider(object : MusicProvider {
                override val sourceId = this@PluginManagerTest.source
                override val displayName = "Test"
                override val capabilities = emptySet<MusicCapability>()
            }, Closeable {})
        }, cancelAuthorization = { cancelled++ })
        try {
            val manifest = manager.install(archive("1.0.0"))
            manager.enable(source)
            manager.commitOAuthAccount(source, manifest) {
                assertEquals(0, cancelled)
                assertNull(registry[source])
            }
            assertNotNull(registry[source])
            manager.changeAccount(source, manifest) {
                assertEquals(1, cancelled)
                assertNull(registry[source])
            }
            manager.disable(source)
            assertFails { manager.commitOAuthAccount(source, manifest) { error("must not save") } }
        } finally { manager.close(); root.deleteRecursively() }
    }

    @Test fun accountMutationWithdrawsOldProviderBeforeCredentialsChangeAndPreservesPrimaryFailure() {
        val root = Files.createTempDirectory("manager-account").toFile()
        val registry = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()))
        var closes = 0
        var failPreparation = false
        val manager = PluginManager(PluginPackageStore(root), registry, PluginManager.ProviderFactory {
            check(!failPreparation) { "restore failed" }
            PluginManager.LoadedProvider(object : MusicProvider {
                override val sourceId = this@PluginManagerTest.source
                override val displayName = "Test"
                override val capabilities = emptySet<MusicCapability>()
            }, Closeable { closes++ })
        })
        try {
            val manifest = manager.install(archive("1.0.0"))
            manager.enable(source)
            val primary = IllegalStateException("selection failed")
            val failure = assertFailsWith<IllegalStateException> {
                manager.commitAccount(source, manifest) {
                    assertNull(registry[source]); assertEquals(1, closes)
                    failPreparation = true
                    throw primary
                }
            }
            assertSame(primary, failure)
            assertEquals("restore failed", failure.suppressed.single().message)
            assertNull(registry[source])
            assertEquals(PluginManager.Status.Failed, manager.plugins.value[source]?.status)
        } finally { manager.close(); root.deleteRecursively() }
    }
}
