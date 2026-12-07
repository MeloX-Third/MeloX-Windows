package melox.playback

import melox.audio.MusicQualityRuntime
import melox.music.model.AudioQualityTier
import melox.music.model.MusicResourceId
import melox.music.model.MusicSource
import melox.music.model.MusicTrack
import melox.music.model.PlaybackResolution
import melox.music.model.ProviderTrackMetadata
import melox.music.model.SourceId
import melox.music.model.MeloXTrackJson
import melox.music.provider.MusicCapability
import melox.music.provider.MusicProviderRegistry
import melox.music.provider.PlaybackCapability
import melox.platform.logDebug
import melox.platform.logInfo
import melox.platform.logWarn
import java.io.IOException
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adds provider-aware `melox://track/...` URIs while delegating every legacy
 * `melox://song/<Long>` URI to the untouched NetEase resolver.
 *
 * Desktop stub: Media3 `ResolvingDataSource` is replaced by a simple resolver
 * that maps provider URIs to playback URLs. The desktop player will call
 * [resolveProviderRequest] directly instead of going through a DataSpec.
 */
class ProviderPlaybackResolver(
    private val neteaseResolver: NeteasePlaybackResolver,
    private val providers: MusicProviderRegistry,
    private val authKeyProvider: (MusicSource) -> String = { "" },
    private val providerPlaybackEnabled: (MusicSource) -> Boolean = { true },
    private val chkszPlayback: ChkszPlaybackResolver? = null,
    private val lxUserPlayback: LxUserPlaybackResolver? = null,
    private val thirdPartySourcesEnabled: () -> Boolean = { true },
    private val thirdPartyOnlyForMembership: () -> Boolean = { false },
    private val crossProviderFallback: CrossProviderPlaybackFallbackResolver? = null,
    thirdPartyPlayback: ThirdPartyPlaybackResolver? = null,
    private val localSourceProvider: (MusicResourceId) -> String? = { null },
) {
    private val fallbackChain = PlaybackFallbackChain(crossProviderFallback, thirdPartyPlayback ?: ThirdPartyPlaybackResolver(
        thirdPartySourcesEnabled, thirdPartyOnlyForMembership, chkszPlayback, lxUserPlayback))
    private data class ResolveKey(
        val requestUri: String,
        val authKey: String,
        val quality: AudioQualityTier,
        val sourceIdentity: String,
    )
class ResolvedRequest(
        val uri: String,
        val headers: Map<String, String> = emptyMap(),
        val expiresAtEpochMs: Long? = null,
    )

    private val cacheLock = Any()
    private val resolvedUris = object : LinkedHashMap<ResolveKey, ResolvedRequest>(MAX_RESOLVED_URIS, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ResolveKey, ResolvedRequest>?): Boolean =
            size > MAX_RESOLVED_URIS
    }
    private val inFlight = ConcurrentHashMap<ResolveKey, CompletableFuture<ResolvedRequest>>()

    private fun queryParam(uri: java.net.URI, key: String): String? {
        val query = uri.rawQuery ?: return null
        for (param in query.split("&")) {
            val parts = param.split("=", limit = 2)
            if (parts.firstOrNull() == key) return parts.getOrNull(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        }
        return null
    }

    fun resolveUri(uri: String): ResolvedRequest {
        val neteaseResolved = neteaseResolver.resolveUri(uri)
        if (neteaseResolved.cacheIdentity == "netease" && neteaseResolved.uri != uri) {
            return ResolvedRequest(neteaseResolved.uri, neteaseResolved.headers)
        }
        return resolveProviderRequest(uri)
    }

    fun resolveProviderRequest(uri: String): ResolvedRequest {
        val parsed = java.net.URI(uri)
        if (parsed.scheme != MeloXScheme) throw IOException("Unsupported scheme: ${parsed.scheme}")
        if (parsed.host == LegacySongHost) {
            val netease = neteaseResolver.resolveUri(uri)
            return ResolvedRequest(netease.uri, netease.headers)
        }
        if (parsed.host != ProviderTrackHost) throw IOException("Unsupported MeloX host: ${parsed.host}")
        val dynamicSource = parsed.path.substringAfter('/').substringBefore('/').let(SourceId::parse)
            ?.takeIf { it.builtIn == null }
        if (dynamicSource != null) return resolveDynamicRequest(parsed, dynamicSource)
        val source = parseSource(parsed) ?: throw IOException("Invalid MeloX provider source: $uri")
        if (!providerPlaybackEnabled(source)) {
            throw IOException("${source.displayName} 播放接口已由远程兼容性配置临时关闭")
        }
        val resourceValue = parsed.path.substringAfter('/').substringAfter('/').takeIf(String::isNotBlank)
            ?: throw IOException("Invalid MeloX provider track ID: $uri")
        val quality = currentQuality(parsed)
        // Unified/provider search must share the authenticated, downloaded and
        // unavailable-source fallback chain with legacy NetEase song search.
        // Delegate before this provider cache so fallback/account changes stay live.
        if (source == MusicSource.Netease) {
            val numericId = resourceValue.toLongOrNull()?.takeIf { it > 0L }
                ?: throw IOException("Invalid NetEase track ID: $resourceValue")
            val netease = neteaseResolver.resolveUri(NeteasePlaybackResolver.uriForSong(
                songId = numericId,
                quality = MusicQualityRuntime.selected,
                title = queryParam(parsed, TrackTitleQuery),
                artist = queryParam(parsed, TrackArtistsQuery)?.split('\u001f')?.joinToString(" / "),
                durationMs = queryParam(parsed, TrackDurationQuery)?.toLongOrNull(),
            ))
            return ResolvedRequest(netease.uri, netease.headers, netease.expiresAtEpochMs)
        }
        val key = ResolveKey(uri, authKeyProvider(source), quality,
            fallbackChain.cacheIdentity())
        cached(key)?.let { return it }
        val pending = CompletableFuture<ResolvedRequest>()
        val existing = inFlight.putIfAbsent(key, pending)
        if (existing != null) return runCatching { existing.get() }
            .getOrElse { throw IOException("Unable to resolve provider playback source", it.cause ?: it) }

        return try {
            val id = MusicResourceId(source, resourceValue)
            val track = MusicTrack(
                id = id,
                title = queryParam(parsed, TrackTitleQuery).orEmpty(),
                artists = queryParam(parsed, TrackArtistsQuery).orEmpty().split('\u001f')
                    .filter(String::isNotBlank)
                    .map { melox.music.model.MusicArtistRef(name = it) },
                durationMs = queryParam(parsed, TrackDurationQuery)?.toLongOrNull(),
                providerMetadata = providerMetadata(parsed, id),
            )
            logDebug(TAG, "resolve detail source=${source.storageValue} id=${resourceValue.take(8)} title=${track.title.take(40)} " +
                "artists=${track.artistText.take(60)} durationMs=${track.durationMs} metadata=${track.providerMetadata.javaClass.simpleName}")
            logInfo(TAG, "Resolve start source=${source.storageValue} quality=${quality.name} thirdParty=${thirdPartySourcesEnabled()}")
            logInfo(
                TAG,
                "Resolve fallback source=${source.storageValue} stage=provider chksz=${chkszPlayback?.cacheIdentity() ?: "unavailable"}",
            )
            val provider = providers.require(source)
            val playback = provider as? PlaybackCapability
                ?: throw IOException("${provider.displayName} 当前没有实现播放能力")
            val resolution = runBlocking(Dispatchers.IO) {
                playback.resolvePlayback(track, quality)
            }
            fun fallbackOrThrow(message: String, membershipFailure: Boolean): ResolvedRequest {
                val fallback = fallbackChain.resolve(track, quality, membershipFailure) ?: throw IOException(message)
                fallback.crossProvider?.let { cross -> ProviderPlaybackQualityRuntime.recordActual(id, quality, cross.actualQuality) }
                return ResolvedRequest(fallback.url, fallback.requestHeaders, fallback.expiresAtEpochMs)
            }
            val result = when (resolution) {
                is PlaybackResolution.Playable -> {
                    if (source == MusicSource.Jellyfin && resolution.actualQuality == null) {
                        ProviderPlaybackQualityRuntime.clear(id)
                    } else ProviderPlaybackQualityRuntime.recordActual(
                        id = id,
                        requested = quality,
                        actual = resolution.actualQuality ?: resolution.requestedQuality,
                    )
                    ResolvedRequest(resolution.url, resolution.requestHeaders, resolution.expiresAtEpochMs)
                }
                is PlaybackResolution.Preview -> ResolvedRequest(resolution.url, emptyMap())
                PlaybackResolution.LoginRequired -> throw IOException("${provider.displayName} 需要登录后播放")
                PlaybackResolution.SubscriptionRequired -> fallbackOrThrow("${provider.displayName} 当前歌曲需要对应会员权益", true)
                PlaybackResolution.RegionRestricted -> fallbackOrThrow("${provider.displayName} 当前地区不可播放", true)
                PlaybackResolution.CopyrightRestricted -> fallbackOrThrow("${provider.displayName} 当前版权不可播放", true)
                is PlaybackResolution.Unavailable -> fallbackOrThrow(resolution.reason ?: "${provider.displayName} 暂时没有可播放音源", false)
            }
            synchronized(cacheLock) { resolvedUris[key] = result }
            pending.complete(result)
            result
        } catch (error: Throwable) {
            pending.completeExceptionally(error)
            throw error
        } finally {
            inFlight.remove(key, pending)
        }
    }

    private fun resolveDynamicRequest(uri: java.net.URI, source: SourceId): ResolvedRequest {
        val segments = uri.path.removePrefix("/").split('/', limit = 2)
        val value = segments.getOrNull(1)?.takeIf(String::isNotBlank)
            ?: throw IOException("Invalid dynamic resource ID")
        val id = MusicResourceId(source, value)
        localSourceProvider(id)?.let { return ResolvedRequest(it) }
        if (providers[source] == null) providers.awaitPluginRestore()
        val generation = providers.generation
        val provider = providers[source] ?: throw IOException("Music source ${source.value} is missing or disabled")
        val plugin = provider as? melox.plugin.PluginMusicProvider ?: throw IOException("Untrusted dynamic playback provider")
        val playback = (provider as? PlaybackCapability)?.takeIf { provider.supports(MusicCapability.Playback) }
            ?: throw IOException("Music source ${source.value} does not support playback")
        val track = queryParam(uri, "standardTrack")?.let { raw ->
            runCatching {
                melox.plugin.PluginJson.check(raw)
                MeloXTrackJson.decode(org.json.JSONObject(raw))
            }.getOrNull()
                ?.takeIf { it.id == id } ?: throw IOException("Invalid dynamic track identity")
        } ?: MusicTrack(id, queryParam(uri, TrackTitleQuery).orEmpty(),
            queryParam(uri, TrackArtistsQuery).orEmpty().split('\u001f').filter(String::isNotBlank)
                .map { melox.music.model.MusicArtistRef(name = it) },
            durationMs = queryParam(uri, TrackDurationQuery)?.toLongOrNull())
        val resolution = runBlocking(Dispatchers.IO) {
            withTimeout(12_000L) { playback.resolvePlayback(track, currentQuality(uri)) }
        }
        if (providers.generation != generation || providers[source] !== provider)
            throw IOException("Music source changed during resolution")
        val refresh = {
            check(providers.generation == generation && providers[source] === provider) { "CANCELLED" }
            val updated = runBlocking(Dispatchers.IO) {
                withTimeout(12_000L) { playback.resolvePlayback(track, currentQuality(uri)) }
            }
            check(providers.generation == generation && providers[source] === provider) { "CANCELLED" }
            when (updated) {
                is PlaybackResolution.Playable -> {
                    check(updated.indexedLocalTrackId == null) { "INVALID_ARGUMENT" }
                    melox.plugin.PluginPlaybackInputs.MediaRequest(updated.url, updated.requestHeaders, updated.expiresAtEpochMs, updated.pluginMediaAccess)
                }
                is PlaybackResolution.Preview -> melox.plugin.PluginPlaybackInputs.MediaRequest(updated.url, emptyMap(), null)
                else -> throw IOException("Music source audio unavailable after refresh")
            }
        }
        return when (resolution) {
            is PlaybackResolution.Playable -> {
                val indexedId = resolution.indexedLocalTrackId
                if (indexedId == null) ResolvedRequest(melox.plugin.PluginPlaybackInputs.register(
                    plugin, providers, generation, resolution.url, resolution.requestHeaders, resolution.expiresAtEpochMs, refresh, resolution.pluginMediaAccess),
                    expiresAtEpochMs = resolution.expiresAtEpochMs)
                else {
                    check(indexedId == value) { "PERMISSION_DENIED" }
                    val current = { providers.generation == generation && providers[source] === plugin }
                    ResolvedRequest(melox.plugin.PluginPlaybackInputs.register(null, current) {
                        val file = plugin.localPlaybackFile?.invoke(indexedId) ?: throw IOException("本地文件不存在或无法读取")
                        file.inputStream()
                    })
                }
            }
            is PlaybackResolution.Preview -> ResolvedRequest(melox.plugin.PluginPlaybackInputs.register(
                plugin, providers, generation, resolution.url, emptyMap(), null, refresh))
            else -> throw IOException("Music source audio unavailable: ${resolution.javaClass.simpleName}")
        }
    }

    private fun cached(key: ResolveKey): ResolvedRequest? = synchronized(cacheLock) {
        resolvedUris[key]?.also { cached ->
            if (cached.expiresAtEpochMs?.let { System.currentTimeMillis() >= it } == true) {
                resolvedUris.remove(key)
                return@synchronized null
            }
        }
    }

    private fun currentQuality(uri: java.net.URI): AudioQualityTier {
        val runtime = MusicQualityRuntime.selected.toCommonTier()
        return runtime.takeIf { MusicQualityRuntime.selected.apiLevel.isNotBlank() }
            ?: queryParam(uri, QualityQuery)
                ?.let { raw -> AudioQualityTier.entries.firstOrNull { it.name == raw } }
            ?: AudioQualityTier.Standard
    }

    private fun parseSource(uri: java.net.URI): MusicSource? {
        val raw = uri.path.substringAfter("/").substringBefore("/") ?: return null
        return MusicSource.entries.firstOrNull { it.storageValue == raw }
    }

    private fun providerMetadata(uri: java.net.URI, id: MusicResourceId): ProviderTrackMetadata = when (id.source) {
        MusicSource.Netease -> ProviderTrackMetadata.Netease(
            numericId = id.value.toLongOrNull()
                ?: throw IOException("Invalid NetEase track ID: ${id.value}"),
        )
        MusicSource.QQMusic -> ProviderTrackMetadata.QQMusic(
            songMid = id.value,
            mediaMid = queryParam(uri, QQMediaMidQuery)?.takeIf(String::isNotBlank),
            numericSongId = queryParam(uri, QQNumericIdQuery)?.toLongOrNull(),
        )
        MusicSource.Kugou, MusicSource.KugouLite -> ProviderTrackMetadata.Kugou(
            hash = id.value,
            albumAudioId = queryParam(uri, KugouAlbumAudioIdQuery)?.toLongOrNull(),
            albumId = queryParam(uri, KugouAlbumIdQuery)?.takeIf(String::isNotBlank),
        )
        MusicSource.Kuwo -> ProviderTrackMetadata.Kuwo(
            mid = id.value.toLongOrNull()
                ?: throw IOException("Invalid Kuwo track ID: ${id.value}"),
        )
        MusicSource.AppleMusic -> ProviderTrackMetadata.AppleMusic(
            catalogId = id.value,
            storefront = queryParam(uri, AppleStorefrontQuery).orEmpty().ifBlank { "us" },
            previewUrl = queryParam(uri, ApplePreviewUrlQuery)?.takeIf(String::isNotBlank),
        )
        MusicSource.Bilibili -> {
            val (bvid, cid) = Pair(id.value.substringBefore(":"), id.value.substringAfter(":").toLongOrNull() ?: 0L)
                ?: throw IOException("Invalid Bilibili track ID")
            ProviderTrackMetadata.Bilibili(bvid, cid)
        }
        MusicSource.Spotify -> ProviderTrackMetadata.Spotify(
            id.value,
            queryParam(uri, SpotifyIsrcQuery)?.takeIf(String::isNotBlank),
        )
        MusicSource.YouTubeMusic -> ProviderTrackMetadata.Empty
        MusicSource.Qishui -> ProviderTrackMetadata.Empty
        MusicSource.Jellyfin -> queryParam(uri, "jellyfinServer")?.takeIf(String::isNotBlank)?.let {
            ProviderTrackMetadata.Jellyfin(it, queryParam(uri, "jellyfinPlaylist"), queryParam(uri, "jellyfinEntry"))
        } ?: ProviderTrackMetadata.Empty
        MusicSource.Local -> ProviderTrackMetadata.Local(
            contentUri = queryParam(uri, "localContentUri").orEmpty(),
            fileKey = id.value,
        )
    }

    companion object {
        private const val MeloXScheme = "melox"
        private const val LegacySongHost = "song"
        private const val ProviderTrackHost = "track"
        private const val QualityQuery = "qualityTier"
        private const val QQMediaMidQuery = "qqMediaMid"
        private const val QQNumericIdQuery = "qqNumericId"
        private const val KugouAlbumAudioIdQuery = "kgAlbumAudioId"
        private const val KugouAlbumIdQuery = "kgAlbumId"
        private const val AppleStorefrontQuery = "appleStorefront"
        private const val ApplePreviewUrlQuery = "applePreviewUrl"
        private const val SpotifyIsrcQuery = "spotifyIsrc"
        private const val TrackTitleQuery = "trackTitle"
        private const val TrackArtistsQuery = "trackArtists"
        private const val TrackDurationQuery = "trackDurationMs"
        private const val TAG = "MeloXThirdParty"
        private const val MAX_RESOLVED_URIS = 96

        fun isProviderTrackUri(uri: String): Boolean =
            uri.startsWith("$MeloXScheme://$ProviderTrackHost/")

        fun uriForTrack(
            track: MusicTrack,
            quality: AudioQualityTier,
        ): String = buildString {
            append("$MeloXScheme://$ProviderTrackHost/")
            append(track.id.sourceId.value)
            append("/")
            fun encoded(value: String) = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
            append(encoded(track.id.value))
            val fields = linkedMapOf(QualityQuery to quality.name, TrackTitleQuery to track.title,
                TrackArtistsQuery to track.artists.joinToString("\u001f") { it.name })
            if (track.id.sourceId.builtIn == null) fields["standardTrack"] = MeloXTrackJson.encode(track).toString()
            track.durationMs?.let { fields[TrackDurationQuery] = it.toString() }
            when (val metadata = track.providerMetadata) {
                is ProviderTrackMetadata.Jellyfin -> {
                    fields["jellyfinServer"] = metadata.serverIdentity
                    metadata.playlistId?.let { fields["jellyfinPlaylist"] = it }
                    metadata.playlistEntryId?.let { fields["jellyfinEntry"] = it }
                }
                is ProviderTrackMetadata.Local -> fields["localContentUri"] = metadata.contentUri
                is ProviderTrackMetadata.QQMusic -> {
                    metadata.mediaMid?.let { fields[QQMediaMidQuery] = it }
                    metadata.numericSongId?.let { fields[QQNumericIdQuery] = it.toString() }
                }
                is ProviderTrackMetadata.Kugou -> {
                    metadata.albumAudioId?.let { fields[KugouAlbumAudioIdQuery] = it.toString() }
                    metadata.albumId?.let { fields[KugouAlbumIdQuery] = it }
                }
                is ProviderTrackMetadata.AppleMusic -> {
                    fields[AppleStorefrontQuery] = metadata.storefront
                    metadata.previewUrl?.let { fields[ApplePreviewUrlQuery] = it }
                }
                is ProviderTrackMetadata.Spotify -> metadata.isrc?.let { fields[SpotifyIsrcQuery] = it }
                else -> Unit
            }
            append(fields.entries.joinToString("&", prefix = "?") { "${it.key}=${encoded(it.value)}" })
        }
    }
}
