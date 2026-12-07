package melox.plugin

import java.nio.file.Files
import melox.music.model.*
import melox.music.provider.MusicProviderRegistry
import melox.platform.WindowsDpapi
import melox.provider.local.LocalProvider
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import kotlin.test.*

class PluginProcessProviderFactoryTest {
    @Test fun authorizationRefreshIsConsumedByExactlyOneInvocation() = kotlinx.coroutines.runBlocking {
        org.junit.Assume.assumeTrue(com.sun.jna.Platform.isWindows())
        val root = Files.createTempDirectory("plugin-factory-refresh").toFile()
        val source = requireNotNull(SourceId.parse("plugin:test.factory.refresh"))
        val oauth = PluginOAuthConfiguration("https://api.example.com/authorize", "https://api.example.com/token", "client", emptyList())
        val policy = PluginAuthentication("oauth2Pkce", domains = setOf("api.example.com"), oauth = oauth)
        val manifest = PluginManifest(source, "Factory", "1.0.0", 1, "index.js",
            setOf(PluginCapability.Search, PluginCapability.Playback), policy.domains, authentication = policy)
        val vault = PluginAccountVault(source, root, WindowsDpapi)
        vault.importOAuthAndActivate("Account",
            PluginAccountVault.Tokens("old", "refresh", System.currentTimeMillis() + 3_600_000), policy)
        var requests = 0
        val mediaCredentials = mutableListOf<String?>()
        val capture = PluginAccountInvocation(manifest, vault, root) { candidate, active, lease ->
            PluginHttpBroker(candidate, accountCurrent = active, credential = lease, internalTransport = okhttp3.Interceptor { chain ->
                val request = chain.request()
                val response = okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).message("Fixture")
                if (request.url.encodedPath == "/token") {
                    requests++
                    response.code(200).body("""{"access_token":"refreshed","token_type":"Bearer","expires_in":3600}""".toResponseBody()).build()
                } else {
                    val credential = request.header("Authorization")
                    mediaCredentials += credential
                    response.code(if (credential == "Bearer refreshed") 200 else 403).body("audio".toResponseBody()).build()
                }
            })
        }
        val script = """globalThis.meloxPlugin={async search(host){return {ok:true};},
            async resolvePlayback(host){return {type:'playable',url:'https://api.example.com/audio',credential:'active'};}};"""
        var runtime: PluginProcessRuntime? = null
        try {
            val factory = PluginProcessProviderFactory(createRuntime = { plugin, consumeRefresh ->
                PluginProcessRuntime(plugin, workerLauncher(), { _, _ -> error("uncaptured host context") },
                    context = { method -> capture.capture(method, forceRefresh = consumeRefresh()) }).also { runtime = it }
            })
            val provider = factory.prepare(PluginArchiveReader.Package(manifest, script)).provider as PluginMusicProvider
            val registry = MusicProviderRegistry(listOf(LocalProvider())).also { it.registerDynamic(provider) }
            assertEquals(0, requests)
            val track = MusicTrack(MusicResourceId(source, "track"), "Track", emptyList())
            suspend fun resolve() = provider.resolvePlayback(track, AudioQualityTier.Standard) as PlaybackResolution.Playable
            val initial = resolve()
            val uri = PluginPlaybackInputs.register(provider, registry, registry.generation, initial.url,
                initial.requestHeaders, initial.expiresAtEpochMs, refresh = {
                    val updated = kotlinx.coroutines.runBlocking { resolve() }
                    PluginPlaybackInputs.MediaRequest(updated.url, updated.requestHeaders, updated.expiresAtEpochMs, updated.pluginMediaAccess)
                }, access = assertNotNull(initial.pluginMediaAccess))
            repeat(2) { assertEquals("audio", PluginPlaybackInputs.open(uri).use { it.readBytes().decodeToString() }) }
            assertEquals(1, requests)
            assertEquals(listOf<String?>("Bearer old", "Bearer refreshed", "Bearer refreshed"), mediaCredentials)
            requireNotNull(runtime).invoke("search", JSONArray())
            assertEquals(1, requests)
            vault.activate(null)
            assertFailsWith<IllegalStateException> { PluginPlaybackInputs.open(uri) }
            Unit
        } finally { runtime?.close(); root.deleteRecursively() }
    }

    private fun workerLauncher() = PluginWorkerLauncher {
        val process = ProcessBuilder(java.io.File(System.getProperty("java.home"), "bin/java.exe").absolutePath,
            "-cp", requireNotNull(System.getProperty("melox.test.workerClasspath")), "melox.plugin.PluginWorkerMain")
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        object : PluginWorkerProcess {
            override val input = process.inputStream
            override val output = process.outputStream
            override fun close() { process.destroyForcibly(); process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) }
        }
    }
}
