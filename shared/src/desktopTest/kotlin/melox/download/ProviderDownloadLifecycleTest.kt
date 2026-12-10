package melox.download

import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import melox.music.model.*
import melox.music.provider.*
import kotlin.test.*
import okhttp3.ResponseBody.Companion.toResponseBody

@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class, ObsoleteCoroutinesApi::class)
class ProviderDownloadLifecycleTest {
    @Test fun rejectedPluginDownloadResolvesOnceAndStopsAfterSecondRejection() = runBlocking {
        val main = newSingleThreadContext("download-refresh-main")
        Dispatchers.setMain(main)
        val directory = Files.createTempDirectory("download-refresh").toFile()
        val source = SourceId.parse("plugin:test.download.refresh")!!
        val policy = melox.plugin.PluginAuthentication("apiToken", domains = setOf("api.example.com"))
        val manifest = melox.plugin.PluginManifest(source, "Refresh", "1.0.0", 1, "index.js",
            setOf(melox.plugin.PluginCapability.Download), policy.domains, authentication = policy)
        val registry = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()))
        var resolutions = 0
        var requests = 0
        var alwaysReject = false
        var rejectedStatus = 403
        var refreshes = 0
        val provider = melox.plugin.PluginMusicProvider(manifest) { _, _ ->
            resolutions++
            """{"type":"playable","url":"https://api.example.com/audio/$resolutions","credential":"active","format":"mp3"}"""
        }
        provider.authorizationRefresh = { refreshes++ }
        val lease = object : melox.plugin.PluginCredentialLease {
            override val source = provider.sourceId
            override val token = "host-secret"
            override val policy = manifest.authentication!!
            override val expiresAt: Long? = null
            override fun isCurrent() = true
        }
        provider.mediaAccess = {
            melox.plugin.PluginMediaAccess({ true }) { active ->
                melox.plugin.PluginHttpBroker(manifest, accountCurrent = active, credential = lease,
                    internalTransport = okhttp3.Interceptor { chain ->
                        requests++
                        assertEquals("Bearer host-secret", chain.request().header("Authorization"))
                        okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(if (alwaysReject || requests % 2 == 1) rejectedStatus else 200).message("fixture")
                            .body("audio-fixture".toResponseBody()).build()
                    })
            }
        }
        registry.registerDynamic(provider)
        try {
            val store = MeloXProviderDownloadStore(directory) { registry }
            val first = MusicTrack(MusicResourceId(source, "first"), "First", emptyList())
            withContext(main) { store.start(first) }
            awaitIdle(store)
            assertTrue(store.isDownloaded(first.id))
            assertEquals(2, resolutions)
            assertEquals(2, requests)
            assertEquals(1, refreshes)
            assertEquals("audio-fixture", java.io.File(java.net.URI(store.localPlaybackUri(first.id)!!)).readText())
            alwaysReject = true
            rejectedStatus = 401
            val second = MusicTrack(MusicResourceId(source, "second"), "Second", emptyList())
            withContext(main) { store.start(second) }
            awaitIdle(store)
            assertFalse(store.isDownloaded(second.id))
            assertEquals(4, resolutions)
            assertEquals(4, requests)
            assertEquals(2, refreshes)
            assertFalse(directory.listFiles()!!.any { it.extension == "part" })

            alwaysReject = false
            rejectedStatus = 410
            val third = MusicTrack(MusicResourceId(source, "third"), "Third", emptyList())
            withContext(main) { store.start(third) }
            awaitIdle(store)
            assertTrue(store.isDownloaded(third.id))
            assertEquals(6, resolutions)
            assertEquals(6, requests)
            assertEquals(2, refreshes)
        } finally { Dispatchers.resetMain(); main.close(); directory.deleteRecursively() }
    }

    @Test fun missingSourceRestoresAsManualRetryAndDynamicFileCannotBypassBroker() = runBlocking {
        val main = newSingleThreadContext("provider-download-main")
        Dispatchers.setMain(main)
        val directory = Files.createTempDirectory("provider-lifecycle").toFile()
        val source = SourceId.parse("plugin:example.catalog")!!
        val track = MusicTrack(MusicResourceId(source, "123"), "Track", emptyList())
        val registry = MusicProviderRegistry(listOf(melox.provider.local.LocalProvider()))
        try {
            val store = MeloXProviderDownloadStore(directory) { registry }
            withContext(main) { store.start(track) }
            awaitIdle(store)
            assertEquals("SOURCE_UNAVAILABLE", ProviderDownloadTaskStore(directory).load().single().errorCode)
            val restored = MeloXProviderDownloadStore(directory) { registry }
            withTimeout(5000) { while (withContext(main) { restored.attempts.isEmpty() }) delay(10) }
            assertFalse(restored.isDownloading(track.id))
            val audio = directory.resolve("input.flac").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            registry.registerDynamic(object : MusicProvider, DownloadCapability {
                override val sourceId = source
                override val displayName = "Example"
                override val capabilities = emptySet<MusicCapability>()
                override suspend fun resolveDownload(track: MusicTrack, quality: AudioQualityTier) =
                    PlaybackResolution.Playable(audio.toURI().toString(), requestedQuality = quality, format = "flac")
            })
            withContext(main) { restored.retry(track.id) }
            awaitIdle(restored)
            assertFalse(restored.isDownloaded(track.id))
            assertEquals("SOURCE_UNAVAILABLE", ProviderDownloadTaskStore(directory).load().single().errorCode)
            assertNull(restored.localPlaybackUri(track.id))
            assertFalse(directory.listFiles()!!.any { it.extension == "part" })
            registry.replaceDynamic(melox.plugin.PluginMusicProvider(
                melox.plugin.PluginManifest(source, "Example", "1.0.0", 1, "index.js",
                    setOf(melox.plugin.PluginCapability.Download), emptySet()),
                melox.plugin.PluginInvoker { _, _ -> """{"type":"playable","url":"${audio.toURI()}","format":"flac"}""" }))
            withContext(main) { restored.retry(track.id) }
            awaitIdle(restored)
            assertFalse(restored.isDownloaded(track.id))
            assertEquals("INVALID_ARGUMENT", ProviderDownloadTaskStore(directory).load().single().errorCode)
            assertFalse(directory.listFiles()!!.any { it.extension == "part" })
        } finally { Dispatchers.resetMain(); main.close(); directory.deleteRecursively() }
    }

    @Test fun restoredCredentialedDownloadChecksAccountAndResumesWithFreshResolution() = runBlocking {
        val main = newSingleThreadContext("download-resume-main")
        Dispatchers.setMain(main)
        val directory = Files.createTempDirectory("download-credentialed-resume").toFile()
        val source = requireNotNull(SourceId.parse("plugin:example.downloadresume"))
        val track = MusicTrack(MusicResourceId(source, "download"), "Resume fixture", emptyList())
        val host = "media.example.com"
        val policy = melox.plugin.PluginAuthentication("apiToken", domains = setOf(host))
        val manifest = melox.plugin.PluginManifest(source, "Resume", "1.0.0", 1, "index.js",
            setOf(melox.plugin.PluginCapability.Download), policy.domains, authentication = policy)
        var account = "a".repeat(64)
        val ranges = mutableListOf<String?>()
        var resolutions = 0
        fun registry(): MusicProviderRegistry {
            val provider = melox.plugin.PluginMusicProvider(manifest) { method, _ ->
                assertEquals("resolveDownload", method)
                resolutions++
                """{"type":"playable","url":"https://$host/audio","credential":"active","format":"mp3"}"""
            }
            provider.downloadAccountScope = { account }
            provider.downloadResumeScope = { "stable-package-and-session:$account" }
            provider.mediaAccess = {
                val selected = account
                val lease = object : melox.plugin.PluginCredentialLease {
                    override val source = provider.sourceId
                    override val policy = manifest.authentication!!
                    override val token = "host-only-token"
                    override val expiresAt: Long? = null
                    override fun isCurrent() = selected == account
                }
                melox.plugin.PluginMediaAccess(lease::isCurrent) { active ->
                    melox.plugin.PluginHttpBroker(manifest, accountCurrent = active, credential = lease,
                        internalTransport = okhttp3.Interceptor { chain ->
                            val request = chain.request()
                            assertEquals("Bearer host-only-token", request.header("Authorization"))
                            ranges.add(request.header("Range"))
                            val response = okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                                .message("fixture").header("ETag", "\"audio-v1\"")
                            if (ranges.size == 1) {
                                val truncated = object : okhttp3.ResponseBody() {
                                    override fun contentType(): okhttp3.MediaType? = null
                                    override fun contentLength(): Long = 6
                                    override fun source(): okio.BufferedSource = okio.Buffer().writeUtf8("abc")
                                }
                                response.code(200).body(truncated).build()
                            } else {
                                assertEquals("bytes=3-", request.header("Range"))
                                assertEquals("\"audio-v1\"", request.header("If-Range"))
                                response.code(206).header("Content-Range", "bytes 3-5/6").body("def".toResponseBody()).build()
                            }
                        })
                }
            }
            return MusicProviderRegistry(listOf(melox.provider.local.LocalProvider())).also { it.registerDynamic(provider) }
        }
        try {
            val firstRegistry = registry()
            val first = MeloXProviderDownloadStore(directory) { firstRegistry }
            withContext(main) { first.start(track) }
            awaitIdle(first)
            val saved = ProviderDownloadTaskStore(directory).load().single()
            assertEquals(account, saved.accountScope)
            assertFalse(first.isDownloaded(track.id))
            val part = directory.listFiles()!!.single { it.extension == "part" }
            assertEquals("abc", part.readText())
            for (file in directory.listFiles()!!.filter { it.extension == "json" }) {
                assertFalse(file.readText().contains(host))
                assertFalse(file.readText().contains("host-only-token"))
            }

            account = "b".repeat(64)
            val restoredRegistry = registry()
            val restored = MeloXProviderDownloadStore(directory) { restoredRegistry }
            withTimeout(5000) { while (withContext(main) { restored.attempts.isEmpty() }) delay(10) }
            withContext(main) { restored.start(track, AudioQualityTier.Lossless) }
            awaitIdle(restored)
            val blocked = ProviderDownloadTaskStore(directory).load().single()
            assertEquals("DOWNLOAD_ACCOUNT_CHANGED", blocked.errorCode)
            assertEquals(saved.revision, blocked.revision)
            assertEquals(saved.quality, blocked.quality)
            assertEquals(1, resolutions)
            assertEquals(listOf<String?>(null), ranges)

            account = saved.accountScope!!
            withContext(main) { restored.retry(track.id) }
            awaitIdle(restored)
            assertEquals(listOf(null, "bytes=3-"), ranges)
            assertEquals(2, resolutions)
            assertEquals("abcdef", java.io.File(java.net.URI(requireNotNull(restored.localPlaybackUri(track.id)))).readText())
            assertTrue(ProviderDownloadTaskStore(directory).load().isEmpty())
        } finally { Dispatchers.resetMain(); main.close(); directory.deleteRecursively() }
    }

    @Test fun playbackOnlyProviderDownloadsFullTrackAndPersistsLyrics() = runBlocking {
        val main = newSingleThreadContext("provider-playback-download-main")
        Dispatchers.setMain(main)
        val directory = Files.createTempDirectory("provider-playback-download").toFile()
        val audio = directory.resolve("source.flac").apply { writeBytes("fallback-audio".toByteArray()) }
        val track = MusicTrack(
            MusicResourceId(MusicSource.Kugou, "fallback-1"), "Fallback", emptyList(),
            availability = TrackAvailability.Playable,
        )
        val lyrics = melox.lyrics.LrcLyricsParser.parse("[00:01.00]Saved lyric")
        val provider = object : MusicProvider, PlaybackCapability {
            override val source = MusicSource.Kugou
            override val displayName = "Kugou fixture"
            override val capabilities = setOf(MusicCapability.Playback)
            override suspend fun resolvePlayback(track: MusicTrack, quality: AudioQualityTier) =
                PlaybackResolution.Playable(
                    audio.toURI().toString(), requestedQuality = quality,
                    actualQuality = AudioQualityTier.High, format = "flac",
                )
        }
        val registry = MusicProviderRegistry(listOf(provider))
        val preferences = melox.platform.getPreferences("melox_downloads")
        val previousLyricsSetting = preferences.getBoolean("download_lyrics", true)
        preferences.putBoolean("download_lyrics", true)
        try {
            val store = MeloXProviderDownloadStore(
                directory,
                lyricsLoader = { _, _ -> lyrics },
            ) { registry }
            withContext(main) { store.start(track, AudioQualityTier.Standard) }
            awaitIdle(store)
            assertTrue(store.isDownloaded(track.id))
            assertEquals(AudioQualityTier.High, store.recordFor(track.id)?.quality)
            assertEquals("fallback-audio", java.io.File(java.net.URI(store.localPlaybackUri(track.id)!!)).readText())
            assertEquals(listOf("Saved lyric"), store.localLyrics(track.id)?.lines?.map { it.text })

            withContext(main) { store.remove(track.id) }
            withTimeout(5000) { while (withContext(main) { store.isDownloaded(track.id) }) delay(10) }
            assertNull(store.localLyrics(track.id))
        } finally {
            preferences.putBoolean("download_lyrics", previousLyricsSetting)
            Dispatchers.resetMain(); main.close(); directory.deleteRecursively()
        }
    }

    @Test fun previewOrPreviewOnlyTracksRejectFullTrackDownload() = runBlocking {
        val main = newSingleThreadContext("provider-preview-download-main")
        Dispatchers.setMain(main)
        val directory = Files.createTempDirectory("provider-preview-download").toFile()
        val previewTrack = MusicTrack(
            MusicResourceId(MusicSource.Kugou, "preview-resolution"), "Preview resolution", emptyList(),
            availability = TrackAvailability.Playable,
        )
        val previewOnlyTrack = MusicTrack(
            MusicResourceId(MusicSource.Kugou, "preview-only"), "Preview only", emptyList(),
            availability = TrackAvailability.PreviewOnly,
        )
        var previews = 0
        val provider = object : MusicProvider, DownloadCapability {
            override val source = MusicSource.Kugou
            override val displayName = "Kugou preview fixture"
            override val capabilities = setOf(MusicCapability.Download)
            override suspend fun resolveDownload(track: MusicTrack, quality: AudioQualityTier): PlaybackResolution {
                previews++
                return if (track.id.value == "preview-resolution") {
                    PlaybackResolution.Preview("https://media.example.com/preview.mp3")
                } else {
                    PlaybackResolution.Playable(
                        "https://media.example.com/full.mp3", requestedQuality = quality,
                        actualQuality = quality, format = "mp3",
                    )
                }
            }
        }
        val registry = MusicProviderRegistry(listOf(provider))
        try {
            val store = MeloXProviderDownloadStore(directory) { registry }
            withContext(main) { store.start(previewTrack, AudioQualityTier.Standard) }
            awaitIdle(store)
            assertEquals(1, previews)
            assertFalse(store.isDownloaded(previewTrack.id))
            assertEquals(melox.plugin.PluginErrors.message("DOWNLOAD_FULL_TRACK_UNAVAILABLE"),
                store.errorFor(previewTrack.id))

            withContext(main) { store.start(previewOnlyTrack, AudioQualityTier.Standard) }
            awaitIdle(store)
            assertEquals(2, previews)
            assertFalse(store.isDownloaded(previewOnlyTrack.id))
            assertEquals(melox.plugin.PluginErrors.message("DOWNLOAD_FULL_TRACK_UNAVAILABLE"),
                store.errorFor(previewOnlyTrack.id))
        } finally {
            Dispatchers.resetMain(); main.close(); directory.deleteRecursively()
        }
    }

    private suspend fun awaitIdle(store: MeloXProviderDownloadStore) {
        @Suppress("UNCHECKED_CAST")
        val jobs = MeloXProviderDownloadStore::class.java.getDeclaredField("jobs").let {
            it.isAccessible = true
            it.get(store) as java.util.concurrent.ConcurrentHashMap<String, Job>
        }
        withTimeout(5000) { jobs.values.toList().forEach { it.join() } }
    }
}
