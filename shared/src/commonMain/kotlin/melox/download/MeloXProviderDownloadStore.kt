package melox.download

import melox.network.DesktopTrafficCategory
import melox.network.trafficCategory
import melox.platform.meloXDataDir
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import melox.music.model.AudioQualityTier
import melox.music.model.MusicAlbumRef
import melox.music.model.MusicArtistRef
import melox.music.model.MusicResourceId
import melox.music.model.MusicSource
import melox.music.model.MusicTrack
import melox.music.model.PlaybackResolution
import melox.music.model.ProviderTrackMetadata
import melox.music.provider.DownloadCapability
import melox.music.provider.MusicCapability
import melox.music.provider.MusicProvider
import melox.music.provider.PlaybackCapability
import melox.plugin.PluginMediaFormats
import melox.plugin.PluginMusicProvider
import melox.music.provider.MeloXMusicProviders
import melox.lyrics.LyricsDocument
import melox.lyrics.MeloXLyricsLoad
import melox.music.provider.MusicProviderRegistry
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

data class MeloXProviderDownloadedSong(
    val track: MusicTrack,
    val quality: AudioQualityTier,
    val fileName: String,
    val byteCount: Long,
    val format: String? = null,
    val bitrate: Int? = null,
    val downloadedAt: Long,
    internal val attachmentAudioBytes: Long = byteCount,
)

data class MeloXProviderActiveDownload(
    val track: MusicTrack,
    val quality: AudioQualityTier,
    val receivedByteCount: Long = 0L,
    val expectedByteCount: Long? = null,
    val bytesPerSecond: Long = 0L,
) {
    val fractionCompleted: Float?
        get() = computeDownloadFraction(receivedByteCount, expectedByteCount)
}

/** Persistent download store for provider-native IDs. Legacy NetEase downloads stay untouched. */
class MeloXProviderDownloadStore internal constructor(
    private val directory: File = File(meloXDataDir(), "melox_provider_downloads"),
    private val lyricsLoader: suspend (MusicTrack, MusicProviderRegistry) -> LyricsDocument =
        { track, registry -> MeloXLyricsLoad.shared.load(track, registry) },
    private val folders: DesktopManualDownloadFolder = DesktopManualDownloadFolder(),
    private val registryFactory: () -> melox.music.provider.MusicProviderRegistry = MeloXMusicProviders::create,
) {
    init { directory.mkdirs() }
    private val indexFile = File(directory, "index.json")
    private val taskStore = ProviderDownloadTaskStore(directory)
    private val restoreReady = kotlinx.coroutines.CompletableDeferred<Unit>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val recordsByKey = ConcurrentHashMap<String, MeloXProviderDownloadedSong>()
    private val indexLock = Any()
    private val removedIdentities = ConcurrentHashMap.newKeySet<String>()
    private val removing = ConcurrentHashMap.newKeySet<String>()
    private val transferSession = java.util.UUID.randomUUID().toString()
    private val downloadSlots = kotlinx.coroutines.sync.Semaphore(2)

    private val retryDestinations=ConcurrentHashMap<String,DesktopManualDownloadFolder.Selection>()
    var manualFolderOutcome by androidx.compose.runtime.mutableStateOf<ProviderManualFolderOutcome?>(null)
        private set
    val downloads = mutableStateListOf<MeloXProviderDownloadedSong>()
    val activeDownloads = mutableStateMapOf<String, Boolean>()
    val activeProgress = mutableStateMapOf<String, MeloXProviderActiveDownload>()
    val attempts = mutableStateMapOf<String, ProviderDownloadAttempt>()
    val downloadErrors = mutableStateMapOf<String, String>()
    val aggregateDownloadBytesPerSecond: Long
        get() = activeProgress.values.sumOf { it.bytesPerSecond }
    var taskRecoveryError by androidx.compose.runtime.mutableStateOf<String?>(null)
        private set

    init {
        scope.launch {
            try {
            val restored = withContext(Dispatchers.IO) { readIndex() }
            restored.forEach { record ->
                val identity = key(record.track.id)
                if (identity !in removedIdentities && recordsByKey.putIfAbsent(identity, record) == null) downloads += record
            }
            val tasks = withContext(Dispatchers.IO) {
                taskStore.load().also { saved ->
                    val parts = saved.filter { it.track.id.sourceId.builtIn == null && !isDownloaded(it.track.id) }
                        .mapTo(hashSetOf()) { partFile(key(it.track.id), it.revision).name }
                    directory.listFiles().orEmpty().forEach { file ->
                        when {
                            file.name.endsWith(".part") && file.name !in parts -> PluginDownloadTransfer.clear(file)
                            file.name.endsWith(".part.resume.json") &&
                                (file.name.removeSuffix(".resume.json") !in parts ||
                                    !File(directory, file.name.removeSuffix(".resume.json")).isFile) -> file.delete()
                            file.name.endsWith(".part.resume.json.tmp") -> file.delete()
                        }
                    }
                }
            }
            for (task in tasks) {
                if (isDownloaded(task.track.id)) {
                    withContext(Dispatchers.IO) { taskStore.remove(task.track.id, task.revision) }
                } else if (key(task.track.id) !in removedIdentities && key(task.track.id) !in attempts) {
                    attempts[key(task.track.id)] = ProviderDownloadAttempt(task.track, task.quality, task.revision, task.accountScope)
                    downloadErrors[key(task.track.id)] = melox.plugin.PluginErrors.message(task.errorCode ?: "DOWNLOAD_INTERRUPTED")
                }
            }
            } catch (_: Exception) {
                taskRecoveryError = melox.plugin.PluginErrors.message("PERSISTENCE_FAILED")
            } finally { restoreReady.complete(Unit) }
        }
    }

    fun isDownloaded(id: MusicResourceId): Boolean = recordsByKey[key(id)]?.let { record ->
        File(directory, record.fileName).isFile
    } == true

    fun isDownloading(id: MusicResourceId): Boolean = activeDownloads[key(id)] == true

    fun progressFor(id: MusicResourceId): MeloXProviderActiveDownload? = activeProgress[key(id)]

    fun recordFor(id: MusicResourceId): MeloXProviderDownloadedSong? = recordsByKey[key(id)]

    fun errorFor(id: MusicResourceId): String? = downloadErrors[key(id)]

    fun retry(id: MusicResourceId) {
        val attempt = attempts[key(id)] ?: return
        startOwned(attempt.track,attempt.quality,retryDestinations[key(id)])
    }

    fun dismiss(id: MusicResourceId) {
        val identity = key(id)
        if (jobs.containsKey(identity)) return
        val attempt = attempts[identity] ?: return
        retryDestinations.remove(identity)
        lateinit var cleanup: Job
        cleanup = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                restoreReady.await()
                taskStore.remove(id, attempt.revision)
                PluginDownloadTransfer.clear(partFile(identity, attempt.revision))
                withContext(Dispatchers.Main) {
                    if (attempts[identity]?.revision == attempt.revision) attempts.remove(identity)
                    downloadErrors.remove(identity)
                    activeProgress.remove(identity)
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { downloadErrors[identity] = melox.plugin.PluginErrors.message("PERSISTENCE_FAILED") }
            }
        }
        jobs[identity] = cleanup
        cleanup.invokeOnCompletion { jobs.remove(identity, cleanup) }
        cleanup.start()
    }

    fun remove(id: MusicResourceId) {
        val idKey = key(id)
        if (!removing.add(idKey)) return
        retryDestinations.remove(idKey)
        removedIdentities.add(idKey)
        val owner = jobs[idKey]
        owner?.cancel()
        scope.launch {
            try {
                owner?.join()
                restoreReady.await()
                attempts[idKey]?.let { attempt ->
                    withContext(Dispatchers.IO) { taskStore.remove(id, attempt.revision) }
                    PluginDownloadTransfer.clear(partFile(idKey, attempt.revision))
                }
                recordsByKey.remove(idKey)?.let { record ->
                    withContext(Dispatchers.IO) { File(directory, record.fileName).delete() }
                    withContext(Dispatchers.IO) { lyricsFile(id).delete() }
                    downloads.removeAll { key(it.track.id) == idKey }
                }
                attempts.remove(idKey)
                activeDownloads.remove(idKey)
                activeProgress.remove(idKey)
                downloadErrors.remove(idKey)
                withContext(Dispatchers.IO) { writeIndex() }
            } catch (_: Exception) {
                downloadErrors[idKey] = melox.plugin.PluginErrors.message("PERSISTENCE_FAILED")
            } finally { removing.remove(idKey) }
        }
    }

    fun localPlaybackUri(id: MusicResourceId): String? = recordsByKey[key(id)]
        ?.let { File(directory, it.fileName) }
        ?.takeIf(File::isFile)
        ?.let { it.toURI().toString() }

    // Internal storage UI/testing read using the saved identity. Playback passes its current track,
    // keeping current Jellyfin server identity distinct from the saved record.
    fun localLyrics(id: MusicResourceId): LyricsDocument? =
        recordsByKey[key(id)]?.track?.let(::readBoundPresentationLyrics)

    internal suspend fun presentationLyrics(track: MusicTrack): LyricsDocument? {
        restoreReady.await()
        return withContext(Dispatchers.IO) { readBoundPresentationLyrics(track) }
    }

    private fun readBoundPresentationLyrics(track: MusicTrack): LyricsDocument? {
        // Jellyfin items are server-local. Old records without a server identity
        // are deliberately ineligible. Plugin resource IDs are account-scoped.
        val source = track.id.sourceId.builtIn ?: return null
        if (source == MusicSource.Local) return null
        val series = key(track.id)
        val record = recordsByKey[series]?.takeIf { it.track.id == track.id } ?: return null
        if (source == MusicSource.Jellyfin) {
            val expectedServer = (track.providerMetadata as? ProviderTrackMetadata.Jellyfin)?.serverIdentity
                ?.takeUnless(String::isBlank) ?: return null
            val savedServer = (record.track.providerMetadata as? ProviderTrackMetadata.Jellyfin)?.serverIdentity
            if (expectedServer != savedServer) return null
        }
        val committedMedia = matchingDownloadedMedia(directory, record.fileName, digest(series),
            record.attachmentAudioBytes, record.downloadedAt) ?: return null
        val bytes = readManagedDownloadBytes(directory, lyricsFile(track.id).name, DownloadLyricsLimit,
            committedMedia, record.downloadedAt) ?: return null
        return runCatching { DownloadedLyrics.decode(JSONObject(bytes.toString(Charsets.UTF_8))) }.getOrNull()
            ?.takeIf { recordsByKey[series] === record && it.lines.isNotEmpty() }
    }

    private fun lyricsFile(id: MusicResourceId) = File(directory, "${digest(key(id))}.lyrics.json")

    fun start(track: MusicTrack, quality: AudioQualityTier = AudioQualityTier.Standard) =
        startOwned(track,quality,null) // Private, including non-interactive callers.

    fun startManual(track: MusicTrack, quality: AudioQualityTier = AudioQualityTier.Standard) {
        val selected=try { folders.selected() } catch(_:Exception) {
            manualFolderOutcome=ProviderManualFolderOutcome(track.title,ProviderManualFolderOutcome.Status.Unavailable)
            return startOwned(track,quality,null)
        }
        startOwned(track,quality,selected)
    }

    private fun startOwned(track: MusicTrack, quality: AudioQualityTier, selected:DesktopManualDownloadFolder.Selection?) {
        val idKey = key(track.id)
        if (isDownloaded(track.id) || jobs.containsKey(idKey) || idKey in removing) return
        if(selected!=null) retryDestinations[idKey]=selected else retryDestinations.remove(idKey)
        downloadErrors.remove(idKey)
        activeDownloads[idKey] = true
        activeProgress[idKey] = MeloXProviderActiveDownload(track, quality)
        lateinit var job: Job
        job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            restoreReady.await()
            val previous = withContext(Dispatchers.Main) { attempts[idKey] }
            var attempt = previous ?: ProviderDownloadAttempt(track, quality)
            var staging = partFile(idKey, attempt.revision)
            var destination: File? = null
            var committed = false
            var retainPartial = false
            var acquired = false
            try {
                if (isDownloaded(track.id)) {
                    committed = true
                    withContext(Dispatchers.Main) { attempts.remove(idKey) }
                    return@launch
                }
                val registry = registryFactory()
                val generation = registry.generation
                val provider = registry[track.id.sourceId] ?: error("SOURCE_UNAVAILABLE")
                check(canDownload(registry, track.id.sourceId)) { "UNSUPPORTED_OPERATION" }
                track.id.sourceId.builtIn?.let { builtIn ->
                    check(melox.remoteconfig.MeloXRemoteConfigPolicy.providerPlaybackEnabled(builtIn)) {
                        "SOURCE_UNAVAILABLE"
                    }
                }
                val plugin = provider as? PluginMusicProvider
                val account = plugin?.downloadAccountScope
                val selectedAccount = account?.invoke()
                check(attempt.accountScope == null || attempt.accountScope == selectedAccount) { "DOWNLOAD_ACCOUNT_CHANGED" }
                val next = ProviderDownloadAttempt(track, quality,
                    revision = previous?.takeIf { it.quality == quality }?.revision ?: java.util.UUID.randomUUID().toString(),
                    accountScope = selectedAccount)
                taskStore.save(ProviderDownloadTaskStore.Task(track, quality, next.revision, accountScope = selectedAccount))
                attempt = next
                staging = partFile(idKey, attempt.revision)
                previous?.takeIf { it.revision != attempt.revision }?.let {
                    PluginDownloadTransfer.clear(partFile(idKey, it.revision))
                }
                val current = { registry.generation == generation && registry[track.id.sourceId] === provider && account?.invoke() == selectedAccount }
                withContext(Dispatchers.Main) { attempts[idKey] = attempt }
                downloadSlots.acquire()
                acquired = true
                val playable = resolvePlayable(provider, track, quality)
                val extension = extensionFor(playable.format)
                val fileName = "${digest(idKey)}.$extension"
                val target = File(directory, fileName)
                destination = target
                check(current()) { "SOURCE_UNAVAILABLE" }
                val startedAt = System.nanoTime() / 1_000_000L
                var lastPublishedBytes = 0L
                var lastPublishedAt = startedAt
                val publishProgress: (Long, Long?, Boolean) -> Unit = { received, expected, force ->
                    val now = System.nanoTime() / 1_000_000L
                    if (force || received == 0L || received - lastPublishedBytes >= 64L * 1024L ||
                        now - lastPublishedAt >= 120L) {
                        lastPublishedBytes = received
                        lastPublishedAt = now
                        val speed = if (received > 0L) received * 1_000L / (now - startedAt).coerceAtLeast(1L) else 0L
                        scope.launch(Dispatchers.Main) {
                            if (jobs[idKey] === job) {
                                activeProgress[idKey] = MeloXProviderActiveDownload(
                                    track, quality, received, expected, speed)
                            }
                        }
                    }
                }
                publishProgress(0L, null, true)
                if (track.id.sourceId.builtIn == null) {
                    checkNotNull(plugin) { "SOURCE_UNAVAILABLE" }
                    try {
                        downloadPlugin(plugin, playable, staging, registry.changes, current,
                            "$transferSession|$idKey|$generation|$quality|${playable.format}") { received, total ->
                            publishProgress(received, total, false)
                        }
                    } catch (failure: melox.plugin.PluginMediaHttpException) {
                        if (failure.status !in setOf(401, 403, 410)) throw failure
                        PluginDownloadTransfer.clear(staging)
                        if (failure.status in setOf(401, 403) && playable.pluginMediaAccess != null) plugin.requestAuthorizationRefresh()
                        currentCoroutineContext().ensureActive()
                        check(current()) { "SOURCE_UNAVAILABLE" }
                        val refreshed = resolvePlayable(provider, track, quality)
                        check(current()) { "SOURCE_UNAVAILABLE" }
                        require(refreshed.format == playable.format) { "UNSUPPORTED_MEDIA_FORMAT" }
                        downloadPlugin(plugin, refreshed, staging, registry.changes, current,
                            "$transferSession|$idKey|$generation|$quality|${refreshed.format}") { received, total ->
                            publishProgress(received, total, false)
                        }
                    }
                } else download(track, plugin, playable, staging) { received, total -> publishProgress(received, total, false) }
                publishProgress(staging.length(), staging.length(), true)
                currentCoroutineContext().ensureActive()
                check(current()) { "SOURCE_UNAVAILABLE" }
                java.nio.file.Files.move(staging.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                val lyrics = lyricsFile(track.id)
                val downloadLyrics = melox.platform.getPreferences("melox_downloads")
                    .getBoolean("download_lyrics", true)
                if (!downloadLyrics || !DownloadedLyrics.save(track, lyrics) { saved ->
                        lyricsLoader(saved, registry)
                    }) {
                    withContext(Dispatchers.IO) { lyrics.delete() }
                }
                val record = MeloXProviderDownloadedSong(
                    track = track,
                    quality = playable.actualQuality ?: quality,
                    fileName = fileName,
                    byteCount = target.length(),
                    format = playable.format,
                    bitrate = playable.bitrate,
                    downloadedAt = System.currentTimeMillis(),
                )
                withContext(Dispatchers.Main) {
                    currentCoroutineContext().ensureActive()
                    if (jobs[idKey] !== job) return@withContext
                    removedIdentities.remove(idKey)
                    recordsByKey[idKey] = record
                    downloads.removeAll { key(it.track.id) == idKey }
                    downloads += record
                }
                withContext(NonCancellable + Dispatchers.IO) {
                    writeIndex()
                    committed = true
                }
                taskStore.remove(track.id, attempt.revision)
                val owner=currentCoroutineContext()
                val result=publishManualProviderFile(folders,selected,track,
                    authorized=provider is DownloadCapability && plugin==null && track.id.sourceId.builtIn!=MusicSource.AppleMusic,
                    audio=target){ owner.ensureActive(); check(current()) { "SOURCE_UNAVAILABLE" } }
                withContext(Dispatchers.Main) {
                    attempts.remove(idKey); downloadErrors.remove(idKey);retryDestinations.remove(idKey)
                    if(result!=null) manualFolderOutcome=result
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                retryDestinations.remove(idKey)
                withContext(NonCancellable) {
                    runCatching { taskStore.remove(track.id, attempt.revision) }.onFailure {
                        withContext(Dispatchers.Main) { downloadErrors[idKey] = melox.plugin.PluginErrors.message("PERSISTENCE_FAILED") }
                    }.onSuccess { withContext(Dispatchers.Main) { attempts.remove(idKey); downloadErrors.remove(idKey) } }
                }
                throw cancelled
            } catch (failure: Exception) {
                val code = melox.plugin.PluginErrors.code(failure)
                retainPartial = (failure is java.io.IOException || code in setOf("DOWNLOAD_ACCOUNT_CHANGED", "SOURCE_UNAVAILABLE")) &&
                    File(staging.path + ".resume.json").isFile
                val saved = runCatching {
                    taskStore.save(ProviderDownloadTaskStore.Task(attempt.track, attempt.quality, attempt.revision, code, attempt.accountScope))
                }.isSuccess
                if (!saved) retainPartial = false
                withContext(Dispatchers.Main) {
                    if (saved) attempts[idKey] = attempt
                    downloadErrors[idKey] = melox.plugin.PluginErrors.message(if (saved) code else "PERSISTENCE_FAILED")
                }
            } finally {
                if (acquired) downloadSlots.release()
                if (!retainPartial) PluginDownloadTransfer.clear(staging)
                if (!committed) {
                    destination?.delete()
                    lyricsFile(track.id).delete()
                    withContext(NonCancellable + Dispatchers.Main) {
                        recordsByKey.remove(idKey)
                        downloads.removeAll { key(it.track.id) == idKey }
                    }
                }
                withContext(NonCancellable + Dispatchers.Main) { activeDownloads.remove(idKey); activeProgress.remove(idKey) }
            }
        }
        jobs[idKey] = job
        job.invokeOnCompletion {
            jobs.remove(idKey, job)
            scope.launch {
                if (!jobs.containsKey(idKey)) { activeDownloads.remove(idKey); activeProgress.remove(idKey) }
            }
        }
        job.start()
    }

    private suspend fun resolvePlayable(
        provider: MusicProvider,
        track: MusicTrack,
        quality: AudioQualityTier,
    ): PlaybackResolution.Playable {
        val resolution = kotlinx.coroutines.withTimeoutOrNull(30_000L) {
            when {
                provider is DownloadCapability &&
                    (provider !is PluginMusicProvider || provider.supports(MusicCapability.Download)) ->
                    provider.resolveDownload(track, quality)
                provider is PlaybackCapability -> provider.resolvePlayback(track, quality)
                else -> error("UNSUPPORTED_OPERATION")
            }
        } ?: error("NETWORK_REQUEST_FAILED")
        check(track.availability != melox.music.model.TrackAvailability.PreviewOnly) {
            "DOWNLOAD_FULL_TRACK_UNAVAILABLE"
        }
        return when (resolution) {
            is PlaybackResolution.Playable -> resolution
            PlaybackResolution.LoginRequired -> error("LOGIN_REQUIRED")
            is PlaybackResolution.Preview, PlaybackResolution.SubscriptionRequired,
            PlaybackResolution.CopyrightRestricted, PlaybackResolution.RegionRestricted ->
                error("DOWNLOAD_FULL_TRACK_UNAVAILABLE")
            is PlaybackResolution.Unavailable -> error("DOWNLOAD_FAILED")
        }
    }

    @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
    private suspend fun downloadPlugin(provider: melox.plugin.PluginMusicProvider,
        resolution: PlaybackResolution.Playable, destination: File,
        changes: kotlinx.coroutines.flow.StateFlow<Long>, current: () -> Boolean, scopeIdentity: String,
        onProgress: (Long, Long?) -> Unit = { _, _ -> }) = kotlinx.coroutines.coroutineScope {
        val broker = resolution.pluginMediaAccess?.broker(current)
            ?: melox.plugin.PluginHttpBroker(provider.manifest, accountCurrent = current)
        val observer = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            changes.collect { if (!current()) broker.close() }
        }
        val cancellation = currentCoroutineContext()[Job]!!.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause != null) broker.close()
        }
        try {
            broker.use { transport ->
                val active = { current() && (resolution.pluginMediaAccess?.current?.invoke() ?: true) }
                val stamp = provider.downloadResumeScope?.invoke()
                val identity = stamp ?: scopeIdentity.takeIf { resolution.pluginMediaAccess == null }
                val resumeScope = identity?.let {
                    val headers = JSONArray(resolution.requestHeaders.toSortedMap().map { (name, value) ->
                        JSONArray(listOf(name, value))
                    })
                    val representation = JSONArray().put(it).put(destination.name).put(resolution.requestedQuality.name)
                        .put(resolution.format.orEmpty()).put(resolution.pluginMediaAccess != null).put(resolution.url).put(headers)
                    digest(representation.toString())
                }
                PluginDownloadTransfer.run(destination, resumeScope, active, onProgress) { offset, etag ->
                    check(provider.downloadResumeScope?.invoke() == stamp) { "DOWNLOAD_ACCOUNT_CHANGED" }
                    transport.openMediaResponse(resolution.url, resolution.requestHeaders,
                        resolution.pluginMediaAccess != null, offset, etag)
                }
                check(provider.downloadResumeScope?.invoke() == stamp) { "DOWNLOAD_ACCOUNT_CHANGED" }
            }
        } finally { cancellation.dispose(); observer.cancel() }
    }

    private fun partFile(identity: String, revision: String) = File(directory, "${digest(identity)}-$revision.part")

    @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
    private suspend fun download(track: MusicTrack, plugin: PluginMusicProvider?,
        resolution: PlaybackResolution.Playable, destination: File,
        onProgress: (Long, Long?) -> Unit = { _, _ -> }) {
        destination.parentFile?.mkdirs()
        val local = when {
            resolution.indexedLocalTrackId != null -> {
                check(resolution.indexedLocalTrackId == track.id.value && plugin != null &&
                    melox.plugin.PluginCapability.LocalMedia in plugin.manifest.capabilities) {
                    "PERMISSION_DENIED"
                }
                File(resolution.url)
            }
            resolution.url.startsWith("file:") -> {
                check(plugin == null) { "PERMISSION_DENIED" }
                File(java.net.URI(resolution.url))
            }
            else -> null
        }
        if (local != null) {
            AudioDownloadLimit.check(local.length())
            val total = local.length().takeIf { it > 0L }
            onProgress(0L, total)
            local.inputStream().use { input ->
                destination.outputStream().use { output -> copyAudio(input, output, total, onProgress) }
            }
            onProgress(destination.length(), destination.length().takeIf { it > 0L })
            return
        }
        val request = Request.Builder().url(resolution.url).trafficCategory(DesktopTrafficCategory.Download).apply {
            resolution.requestHeaders.forEach(::header)
        }.build()
        PluginMediaFormats.check(resolution.url, resolution.format)
        val call = melox.network.MeloXHttpClient.shared.newCall(request)
        val cancellation = currentCoroutineContext()[Job]!!.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause != null) call.cancel()
        }
        try { call.execute().use { response ->
            check(response.isSuccessful) { "下载失败: HTTP ${response.code}" }
            require(!PluginMediaFormats.unsupportedMime(response.header("Content-Type").orEmpty())) {
                "UNSUPPORTED_MEDIA_FORMAT"
            }
            val body = requireNotNull(response.body) { "下载响应为空" }
            AudioDownloadLimit.check(body.contentLength())
            val expected = body.contentLength().takeIf { it > 0L }
            onProgress(0L, expected)
            body.byteStream().use { input ->
                destination.outputStream().use { output -> copyAudio(input, output, expected, onProgress) }
            }
            onProgress(destination.length(), expected ?: destination.length().takeIf { it > 0L })
        } } finally { cancellation.dispose() }
    }

    private suspend fun copyAudio(input: java.io.InputStream, output: java.io.OutputStream,
        expected: Long?, onProgress: (Long, Long?) -> Unit) {
        val buffer = ByteArray(32 * 1024)
        var count = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) return
            count += read
            AudioDownloadLimit.check(count)
            output.write(buffer, 0, read)
            onProgress(count, expected)
        }
    }

    private fun readIndex(): List<MeloXProviderDownloadedSong> = runCatching {
        if (!indexFile.isFile) return emptyList()
        val bytes = readManagedDownloadBytes(directory, indexFile.name, 64 * 1024 * 1024) ?: return emptyList()
        val array = JSONArray(bytes.toString(Charsets.UTF_8))
        buildList {
            for (index in 0 until array.length()) {
                val json = array.optJSONObject(index) ?: continue
                val source = melox.music.model.SourceId.parse(json.optString("source")) ?: continue
                val id = json.optString("id").takeIf(String::isNotBlank) ?: continue
                val fileName = json.optString("fileName").takeIf(String::isNotBlank) ?: continue
                val track = if (json.has("track")) {
                    ProviderDownloadIndexCodec.decodeTrack(json) ?: continue
                } else MusicTrack(
                    id = MusicResourceId(source, id),
                    title = json.optString("title", "未知歌曲"),
                    artists = json.optString("artists").split(" / ").filter(String::isNotBlank)
                        .map { name -> MusicArtistRef(name = name) },
                    album = json.optString("album").takeIf(String::isNotBlank)
                        ?.let { name -> MusicAlbumRef(name = name) },
                    artworkUrl = json.optString("artworkUrl").takeIf(String::isNotBlank),
                    durationMs = json.optLong("durationMs").takeIf { it > 0L },
                    providerMetadata = if (source.builtIn == MusicSource.Spotify) {
                        ProviderTrackMetadata.Spotify(id)
                    } else ProviderTrackMetadata.Empty,
                )
                val file = File(directory, fileName)
                if (file.isFile) add(
                    MeloXProviderDownloadedSong(
                        track = track,
                        quality = AudioQualityTier.entries.firstOrNull { it.name == json.optString("quality") }
                            ?: AudioQualityTier.Standard,
                        fileName = fileName,
                        byteCount = file.length(),
                        format = json.optString("format").takeIf(String::isNotBlank),
                        bitrate = json.optInt("bitrate").takeIf { it > 0 },
                        downloadedAt = json.optLong("downloadedAt"),
                        attachmentAudioBytes = json.optLong("attachmentAudioBytes",
                            json.optLong("byteCount", file.length())),
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun writeIndex() = synchronized(indexLock) {
        val records = recordsByKey.values.toList()
        val array = JSONArray()
        records.forEach { record ->
            val track = record.track
            array.put(JSONObject().apply {
                put("source", track.id.sourceId.value)
                put("track", melox.music.model.MeloXTrackJson.encode(track))
                put("id", track.id.value)
                put("title", track.title)
                put("artists", track.artistText)
                put("album", track.album?.name.orEmpty())
                put("artworkUrl", track.artworkUrl.orEmpty())
                put("durationMs", track.durationMs ?: 0L)
                put("quality", record.quality.name)
                put("fileName", record.fileName)
                put("byteCount", record.byteCount)
                put("format", record.format.orEmpty())
                put("bitrate", record.bitrate ?: 0)
                put("downloadedAt", record.downloadedAt)
                put("attachmentAudioBytes", record.attachmentAudioBytes)
            })
        }
            // Reading failure must leave the previous index intact, rather than
            // replacing unknown or corrupt data with a partial in-memory view.
            val previous = if (indexFile.isFile) JSONArray(indexFile.readText()) else JSONArray()
            val merged = ProviderDownloadIndexCodec.merge(previous, array, removedIdentities.toSet())
            val temporary = java.nio.file.Files.createTempFile(directory.toPath(), "index-", ".tmp")
            try {
                java.nio.file.Files.writeString(temporary, merged.toString())
                java.nio.file.Files.move(temporary, indexFile.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally { java.nio.file.Files.deleteIfExists(temporary) }
    }

    private fun extensionFor(format: String?): String = when (format?.lowercase()) {
        "mp3", "wav", "flac" -> format.lowercase()
        "m4a", "mp4" -> "m4a"
        "opus", "ogg" -> "ogg"
        else -> "audio"
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun key(id: MusicResourceId): String = "${id.sourceId.value}:${id.value}"

    companion object {
        fun canDownload(
            registry: MusicProviderRegistry,
            source: melox.music.model.SourceId,
        ): Boolean {
            if (source.builtIn == MusicSource.AppleMusic) return false
            val provider = registry[source] ?: return source.builtIn == MusicSource.Kugou
            return (provider is DownloadCapability &&
                (provider !is PluginMusicProvider || provider.supports(MusicCapability.Download))) ||
                (provider is PlaybackCapability && provider.supports(MusicCapability.Playback))
        }

        @Volatile private var instance: MeloXProviderDownloadStore? = null

        fun get(): MeloXProviderDownloadStore =
            instance ?: synchronized(this) {
                instance ?: MeloXProviderDownloadStore().also { instance = it }
            }
    }
}

data class ProviderDownloadAttempt(val track: MusicTrack, val quality: AudioQualityTier,
    val revision: String = java.util.UUID.randomUUID().toString(), val accountScope: String? = null)
