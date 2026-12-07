package melox.plugin

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import melox.music.model.AudioQualityTier
import melox.music.model.MusicResourceId
import melox.music.model.SourceId
import melox.music.provider.MusicProviderRegistry
import melox.platform.getPreferences
import melox.platform.WindowsDpapi
import melox.playback.NeteasePlaybackResolver
import melox.playback.ProviderPlaybackResolver
import melox.player.FfmpegPcmDecoder
import melox.provider.local.LocalMusicRepository
import melox.provider.local.LocalScanRoot
import kotlin.test.*
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject

class PluginPackagedFixtureTest {
    @Test fun packagedArchiveInstallsEnablesAndRunsThroughProductionWorkerBundle() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue(com.sun.jna.Platform.isWindows())
        val root = File("build/pf-${UUID.randomUUID().toString().take(8)}").absoluteFile
        val storageRoot = Files.createTempDirectory("packaged-fixture-storage").toFile()
        val source = requireNotNull(SourceId.parse("plugin:example.packaged"))
        val manifest = JSONObject().put("id", "example.packaged").put("name", "Packaged").put("version", "1.0.0")
            .put("apiVersion", 1).put("entry", "index.js").put("capabilities", listOf("search", "ui", "authentication"))
            .put("networkDomains", listOf("api.example.com", "login.example.com"))
            .put("authentication", JSONObject().put("type", "session").put("domains", listOf("api.example.com"))
                .put("loginDomains", listOf("login.example.com")).put("fields", listOf("token")))
            .put("contributions", listOf(mapOf("id" to "trackTools", "title" to "Track tools", "slot" to "songMenu"))).toString()
        val script = """
            globalThis.meloxPlugin = {
              search: async (query, page, pageSize, host) => {
                if (query === "denied") await host.auth.signOut();
                return {items: [], page, pageSize, hasMore: false};
              },
              accountSummary: host => host.account,
              authenticationStatus: host => host.account ? {type: "signedIn", account: host.account} : {type: "signedOut"},
              uiPage: async ({entry, page, index, query, scope}, host) => {
                if (query === "login") await host.http.request({url: "https://login.example.com/qr", jar: "login"});
                return {
                  template: "settings", title: [entry, page, index, query, scope.type, scope.id].join("/"),
                  controls: [{id: "save", type: "button", label: "Save"}],
                  tracks: [{id: "track-1", title: "Fixture track", artists: [{name: "Fixture artist"}]}]
                };
              },
              uiAction: async ({control, value}, host) => {
                if (control === "login" || control === "malformed") {
                  await host.auth.commitSession({displayName: "QR account", accountId: "remote-id", jarFields: {token: "sid"}});
                  if (control === "malformed") return {refresh: "invalid"};
                  return {message: "Signed in"};
                }
                if (control === "logout") { await host.auth.signOut(); return {}; }
                return {message: control + ":" + value.join(","), refresh: false};
              }
            };
        """.trimIndent()
        val archive = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                mapOf("manifest.json" to manifest, "index.js" to script).forEach { (name, text) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
                }
            }
        }.toByteArray()
        val launcher = fixtureLauncher(root)
        val registry = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()))
        val vault = PluginAccountVault(source, storageRoot, WindowsDpapi)
        val factory = PluginProcessProviderFactory { plugin, _ ->
            val accounts = PluginAccountInvocation(plugin.manifest, vault, storageRoot) { candidate, active, credential ->
                PluginHttpBroker(candidate, accountCurrent = active, credential = credential, internalTransport = Interceptor { chain ->
                    assertEquals("https://login.example.com/qr", chain.request().url.toString())
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("Set-Cookie", "sid=qr-fixture; Path=/; Secure; HttpOnly").body("{}".toResponseBody()).build()
                })
            }
            PluginProcessRuntime(plugin, launcher, { _, _ -> error("missing account invocation") },
                context = { method -> accounts.capture(method) })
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
            assertEquals("PERMISSION_DENIED", assertFails { provider.searchSongs("denied", 1, 30) }.message)
            manager.uiPage(enabled, request.copy(query = "login"))
            assertFailsWith<IllegalArgumentException> { manager.uiAction(enabled, request, "malformed") }
            assertNull(vault.selected())
            assertEquals(PluginUiActionResult("Signed in", true), manager.uiAction(enabled, request, "login"))
            assertEquals("remote-id", vault.lease()?.account?.accountId)
            assertEquals("qr-fixture", vault.lease()?.fields?.get("token"))
            assertNotSame(provider, registry[source])
            assertFailsWith<IllegalStateException> { manager.uiPage(enabled, request) }
            val signedIn = manager.plugins.value.getValue(source)
            manager.uiAction(signedIn, request, "logout")
            assertNull(vault.selected())
            val signedOut = manager.plugins.value.getValue(source)
            manager.disable(source)
            assertNull(registry[source])
            assertFailsWith<IllegalStateException> { manager.uiPage(signedOut, request) }
        } finally { manager.close(); storageRoot.deleteRecursively(); root.deleteRecursively() }
    }

    @Test fun localMediaWorkerResolvesAnIndexedTrackWithoutReceivingItsPath() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue(com.sun.jna.Platform.isWindows())
        val suffix = UUID.randomUUID().toString().take(8)
        val root = File("build/pf-$suffix").absoluteFile
        val launcher = fixtureLauncher(root)
        val prefs = getPreferences("melox_test_local_plugin_$suffix")
        val repository = LocalMusicRepository(prefs)
        val sampleRate = 44_100
        val frameBytes = 4
        val frameCount = sampleRate / 2
        val wave = ByteBuffer.allocate(44 + frameCount * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
        wave.put("RIFF".toByteArray()).putInt(36 + frameCount * frameBytes).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(2).putInt(sampleRate).putInt(sampleRate * frameBytes).putShort(4).putShort(16)
            .put("data".toByteArray()).putInt(frameCount * frameBytes)
        repeat(frameCount) { frame ->
            val sample = (if (frame < frameCount / 2) 1000 else -2000).toShort()
            wave.putShort(sample).putShort(sample)
        }
        val music = File(root, "Fixture album").apply { check(mkdir()) }
        val file = File(music, "Fixture artist - Indexed song.wav").apply { writeBytes(wave.array()) }
        repository.addScanRoot(LocalScanRoot(music.absolutePath, 0))
        val manifest = JSONObject().put("id", "example.localfixture").put("name", "Local fixture").put("version", "1.0.0")
            .put("apiVersion", 1).put("entry", "index.js").put("networkDomains", emptyList<String>())
            .put("capabilities", listOf("localMedia", "search", "playback", "favorites", "ui"))
            .put("contributions", listOf(mapOf("id" to "scan", "title" to "Scan fixture", "slot" to "extensions")))
        val script = """
            globalThis.meloxPlugin = {
              search: async (query, page, pageSize, host) => {
                 if (query === 'denied') await host.localMedia.scan();
                const result = await host.localMedia.search(query, page, pageSize);
                if (JSON.stringify(result).includes('file:')) throw {code:'PLUGIN_ERROR'};
                return result;
              },
               isFavorite: (track, host) => host.localMedia.isFavorite(track.id),
               setFavorite: (track, favorite, host) => host.localMedia.setFavorite(track.id, favorite),
               uiPage: () => ({template:'settings', title:'Scan fixture', controls:[{id:'scan', type:'button', label:'Scan'}]}),
               uiAction: async ({control}, host) => {
                 if (control !== 'scan') throw {code:'INVALID_ARGUMENT'};
                 const result = await host.localMedia.scan();
                 return {message:String(result.added), refresh:false};
               },
              resolvePlayback: track => ({type:'localTrack', id:track.title === 'Mismatch' ? '${"b".repeat(24)}' : track.id})
            };
        """.trimIndent()
        val archive = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                for ((name, text) in mapOf("manifest.json" to manifest.toString(), "index.js" to script)) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        val registry = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()))
        val factory = PluginProcessProviderFactory { plugin, _ ->
            PluginProcessRuntime(plugin, launcher, { token, current ->
                PluginHostCalls(token, PluginHttpBroker(plugin.manifest, current), PluginStorage(plugin.manifest.sourceId, null, root), current)
            }, localMedia = PluginLocalMedia(repository))
        }
        val manager = PluginManager(PluginPackageStore(File(root, "store")), registry, factory)
        try {
            val source = manager.install(archive).sourceId
            manager.enable(source)
            val provider = assertIs<PluginMusicProvider>(registry[source])
            assertTrue(provider.searchSongs("Indexed song", 1, 20).items.isEmpty())
            assertEquals("PERMISSION_DENIED", assertFails { provider.searchSongs("denied", 1, 20) }.message)
            val enabled = manager.plugins.value.getValue(source)
            val scan = PluginUiRequest(enabled.manifest.contributions.single())
            assertEquals("Scan fixture", manager.uiPage(enabled, scan).content.getString("title"))
            assertTrue(assertNotNull(manager.uiAction(enabled, scan, "scan").message).toInt() >= 1)
            val record = repository.tracks().single { it.contentUri == file.toURI().toString() }
            val id = record.fileKey
            val track = provider.searchSongs("Indexed song", 1, 20).items.single { it.id.value == id }
            assertEquals(MusicResourceId(source, id), track.id)
            assertEquals("Indexed song", track.title)
            assertEquals("Fixture artist", track.artistText)
            assertFalse(provider.isFavorite(track))
            provider.setFavorite(track, true)
            assertTrue(provider.isFavorite(track))
            assertEquals("PERMISSION_DENIED", assertFails { provider.resolvePlayback(track.copy(title = "Mismatch"), AudioQualityTier.Standard) }.message)
            val resolver = ProviderPlaybackResolver(NeteasePlaybackResolver(cookieProvider = { "" }, localSourceProvider = { null }),
                registry, localSourceProvider = { null })
            val request = resolver.resolveProviderRequest(ProviderPlaybackResolver.uriForTrack(track, AudioQualityTier.Standard))
            assertTrue(PluginPlaybackInputs.isPrivate(request.uri))
            assertContentEquals(wave.array(), PluginPlaybackInputs.open(request.uri).use { it.readBytes() })
            for ((startMs, firstFrame) in listOf(0L to 0, 250L to frameCount / 2)) {
                val expected = wave.array().copyOfRange(44 + firstFrame * frameBytes, wave.capacity())
                FfmpegPcmDecoder(request.uri, startMs = startMs).use { decoder ->
                    val pcm = ByteArray(expected.size)
                    assertEquals(pcm.size, decoder.read(pcm))
                    assertEquals(0, decoder.read(ByteArray(frameBytes)))
                    decoder.verifyExit()
                    assertContentEquals(expected, pcm)
                }
            }
            manager.disable(source)
            assertFailsWith<IllegalStateException> { PluginPlaybackInputs.open(request.uri) }
        } finally { manager.close(); prefs.clear(); root.deleteRecursively() }
    }

    private fun fixtureLauncher(root: File): PluginWorkerLauncher {
        val entries = requireNotNull(System.getProperty("melox.test.workerClasspath")).split(File.pathSeparator).map(::File)
        val jars = entries.filter { it.isFile && (it.name.startsWith("kotlin-stdlib") || it.name.startsWith("json-") || it.name.startsWith("javet")) }
        val runtimeHome = File(System.getProperty("melox.test.workerJavaHome", System.getProperty("java.home")))
        val packagedApp = System.getProperty("melox.test.workerAppDirectory")?.let(::File)
        val workerClasspath = if (packagedApp == null) jars + File("build/classes/kotlin/desktop/main").absoluteFile
            else packagedApp.listFiles().orEmpty().filter { it.isFile && it.extension == "jar" }.also {
                assertTrue(it.isNotEmpty(), "Packaged app must contain application JARs")
            }
        return WindowsPluginWorkerBundle.prepare(File(root, "bundle"), runtimeHome, workerClasspath)
    }
}
