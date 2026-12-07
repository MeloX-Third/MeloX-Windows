package melox.plugin

import melox.music.model.*
import melox.music.provider.*
import melox.lyrics.*
import org.json.JSONArray
import org.json.JSONObject

fun interface PluginInvoker {
    suspend fun invoke(method: String, args: JSONArray): String
}

internal class PluginInvocationResult(
    val json: String,
    val accountChange: (() -> Unit)? = null,
    val mediaAccess: PluginMediaAccess? = null,
)

/** Maps API v1 results after structural checks. Install/runtime ownership belongs to PluginManager. */
class PluginMusicProvider(val manifest: PluginManifest, private val runtime: PluginInvoker) :
    MusicProvider, SearchCapability, CatalogSearchCapability, PlaylistCapability, AlbumCapability,
    ArtistCapability, RankingCatalogCapability, HomeFeedCapability, UserLibraryCapability, LibraryCollectionCapability,
    FavoriteCapability, FavoriteStateCapability, AuthenticationCapability, PlaybackCapability, DownloadCapability,
    FallbackPlaybackCapability, LyricsCapability, PlaylistWriteCapability, PlaylistCreateCapability,
    PlaylistRenameCapability, PlaylistDeleteCapability, PlaylistRemoveMemberCapability, PlaylistReorderCapability {
    internal var mediaAccess: (() -> PluginMediaAccess)? = null
    internal var audioInvoker: (suspend (String, JSONArray) -> PluginInvocationResult)? = null
    internal var downloadResumeScope: (() -> String)? = null
    internal var downloadAccountScope: (() -> String)? = null
    internal var uiActionInvoker: (suspend (String, JSONArray) -> PluginInvocationResult)? = null
    internal var localPlaybackFile: ((String) -> java.io.File?)? = null
    /** Set by the desktop runtime; guarantees the next worker invocation force-refreshes OAuth. */
    @Volatile internal var authorizationRefresh: (() -> Unit)? = null
    internal fun requestAuthorizationRefresh() { authorizationRefresh?.invoke() }
    override val sourceId = manifest.sourceId
    override val displayName = manifest.name
    override val capabilities = manifest.capabilities.mapNotNullTo(mutableSetOf()) {
        when (it) {
            PluginCapability.UserInterface, PluginCapability.LocalMedia -> null
            PluginCapability.Search -> MusicCapability.Search
            PluginCapability.Playback -> MusicCapability.Playback
            PluginCapability.Lyrics -> MusicCapability.Lyrics
            PluginCapability.Playlists -> MusicCapability.Playlists
            PluginCapability.PlaylistWrite -> MusicCapability.PlaylistWrite
            PluginCapability.PlaylistCreate -> MusicCapability.PlaylistCreate
            PluginCapability.PlaylistRename -> MusicCapability.PlaylistRename
            PluginCapability.PlaylistDelete -> MusicCapability.PlaylistDelete
            PluginCapability.PlaylistRemoveMember -> MusicCapability.PlaylistRemoveMember
            PluginCapability.PlaylistReorder -> MusicCapability.PlaylistReorder
            PluginCapability.Albums -> MusicCapability.Albums
            PluginCapability.Artists -> MusicCapability.Artists
            PluginCapability.Rankings -> MusicCapability.Rankings
            PluginCapability.HomeFeed -> MusicCapability.HomeRecommendations
            PluginCapability.UserLibrary -> MusicCapability.Library
            PluginCapability.Favorites -> MusicCapability.Favorites
            PluginCapability.Authentication -> MusicCapability.Authentication
            PluginCapability.Download -> MusicCapability.Download
            PluginCapability.Resolver -> MusicCapability.Resolver
        }
    }
    private val codec = PluginCatalogCodec(manifest)
    private suspend fun call(capability: PluginCapability, method: String, vararg args: Any): String {
        require(capability in manifest.capabilities && method in capability.methods) { "UNSUPPORTED_OPERATION" }
        val result = runtime.invoke(method, JSONArray(args.toList()))
        PluginWireContract.check(method, result)
        return result
    }

    internal suspend fun uiPage(request: PluginUiRequest): PluginUiPage {
        val content = JSONObject(call(PluginCapability.UserInterface, "uiPage", PluginUiContract.request(manifest, request)))
        val tracks = if (content.has("tracks")) codec.list(content, "tracks", 30, codec::track) else emptyList()
        return PluginUiPage(content, tracks)
    }

    internal suspend fun uiAction(request: PluginUiRequest, control: String, value: Any?): Pair<PluginUiActionResult, (() -> Unit)?> {
        val action = PluginUiContract.requestAction(PluginUiContract.request(manifest, request), control, value)
        require(PluginCapability.UserInterface in manifest.capabilities) { "UNSUPPORTED_OPERATION" }
        val result = uiActionInvoker?.invoke("uiAction", JSONArray().put(action))
            ?: PluginInvocationResult(runtime.invoke("uiAction", JSONArray().put(action)))
        PluginWireContract.check("uiAction", result.json)
        val content = JSONObject(result.json)
        return PluginUiActionResult(content.optString("message").takeIf(String::isNotBlank), content.optBoolean("refresh", true)) to
            result.accountChange
    }
    private suspend fun catalog(capability: PluginCapability, method: String, query: String?, page: Int, size: Int): JSONObject {
        require(page > 0 && size in 1..100 && (query == null || query.length <= 1024))
        return JSONObject(if (query == null) call(capability, method, page, size) else call(capability, method, query, page, size))
    }
    override suspend fun searchSongs(query: String, page: Int, pageSize: Int) = codec.tracks(
        catalog(PluginCapability.Search, "search", query, page, pageSize), page, pageSize)
    suspend fun playlists(page: Int = 1, pageSize: Int = 30) = codec.page(
        catalog(PluginCapability.Playlists, "playlists", null, page, pageSize), page, pageSize, codec::playlist)
    override suspend fun writablePlaylists(page: Int, pageSize: Int) = codec.page(
        catalog(PluginCapability.PlaylistWrite, "writablePlaylists", null, page, pageSize), page, pageSize) {
        codec.playlist(it).copy(isEditable = true)
    }
    override suspend fun addTrackToPlaylist(track: MusicTrack, playlist: MusicPlaylistSummary) {
        checkTrack(track); checkWritable(playlist)
        require(track.id.value.toByteArray(Charsets.UTF_8).size <= 4096) { "resource id too large" }
        call(PluginCapability.PlaylistWrite, "addTrackToPlaylist", trackJson(track), playlist.id.value)
    }
    override suspend fun createPlaylist(name: String): MusicPlaylistSummary {
        require(name.isNotBlank() && name.codePointCount(0, name.length) <= 4096) { "invalid playlist name" }
        return codec.playlist(JSONObject(call(PluginCapability.PlaylistCreate, "createPlaylist", name)))
            .copy(isEditable = true)
    }
    override suspend fun renamePlaylist(playlist: MusicPlaylistSummary, name: String) {
        checkWritable(playlist)
        require(name.isNotBlank() && name.codePointCount(0, name.length) <= 4096) { "invalid playlist name" }
        call(PluginCapability.PlaylistRename, "renamePlaylist", playlist.id.value, name)
    }
    override suspend fun deletePlaylist(playlist: MusicPlaylistSummary) {
        checkWritable(playlist)
        call(PluginCapability.PlaylistDelete, "deletePlaylist", playlist.id.value)
    }
    override suspend fun removePlaylistMember(playlist: MusicPlaylistSummary, memberId: String) {
        checkWritable(playlist)
        require(memberId.isNotBlank() && memberId.toByteArray(Charsets.UTF_8).size <= 4096) { "invalid member id" }
        call(PluginCapability.PlaylistRemoveMember, "removePlaylistMember", playlist.id.value, memberId)
    }
    override suspend fun movePlaylistMember(playlist: MusicPlaylistSummary, memberId: String, anchorId: String, before: Boolean) {
        checkWritable(playlist)
        require(memberId != anchorId && listOf(memberId, anchorId).all {
            it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= 4096
        }) { "invalid playlist member or anchor ID" }
        call(PluginCapability.PlaylistReorder, "movePlaylistMember", playlist.id.value, memberId, anchorId, before)
    }
    private fun checkWritable(playlist: MusicPlaylistSummary) {
        require(playlist.id.sourceId == sourceId && playlist.isEditable == true) { "playlist is not writable for this source" }
        require(playlist.id.value.toByteArray(Charsets.UTF_8).size <= 4096) { "playlist id too large" }
    }
    override suspend fun searchPlaylists(query: String, page: Int, pageSize: Int) = codec.page(
        catalog(PluginCapability.Playlists, "searchPlaylists", query, page, pageSize), page, pageSize, codec::playlist)
    override suspend fun searchAlbums(query: String, page: Int, pageSize: Int) = codec.page(
        catalog(PluginCapability.Albums, "searchAlbums", query, page, pageSize), page, pageSize, codec::album)
    override suspend fun searchArtists(query: String, page: Int, pageSize: Int) = codec.page(
        catalog(PluginCapability.Artists, "searchArtists", query, page, pageSize), page, pageSize, codec::artist)
    override suspend fun rankings(page: Int, pageSize: Int) = codec.page(
        catalog(PluginCapability.Rankings, "rankings", null, page, pageSize), page, pageSize, codec::ranking)

    private suspend fun detail(capability: PluginCapability, method: String, id: MusicResourceId, page: Int, size: Int): JSONObject {
        require(id.sourceId == sourceId && page > 0 && size in 1..100)
        return JSONObject(call(capability, method, id.value, page, size))
    }
    override suspend fun playlistDetail(playlist: MusicPlaylistSummary, page: Int, pageSize: Int): MusicPlaylistDetail {
        val value = detail(PluginCapability.Playlists, "playlistDetail", playlist.id, page, pageSize)
        val summary = codec.playlist(value.getJSONObject("summary")); require(summary.id == playlist.id)
        val tracks = codec.tracks(value.getJSONObject("tracks"), page, pageSize)
        val memberIds = value.optJSONArray("memberIds")?.let { members ->
            (0 until members.length()).map { index -> members.getString(index) }
        }
        return MusicPlaylistDetail(summary, tracks.items, tracks.total, tracks.hasMore, memberIds)
    }
    override suspend fun albumDetail(album: MusicAlbumSummary, page: Int, pageSize: Int): MusicAlbumDetail {
        val value = detail(PluginCapability.Albums, "albumDetail", album.id, page, pageSize)
        val summary = codec.album(value.getJSONObject("summary")); require(summary.id == album.id)
        val tracks = codec.tracks(value.getJSONObject("tracks"), page, pageSize)
        return MusicAlbumDetail(summary, tracks.items, tracks.total, tracks.hasMore)
    }
    override suspend fun artistDetail(artist: MusicArtistSummary, page: Int, pageSize: Int): MusicArtistDetail {
        val value = detail(PluginCapability.Artists, "artistDetail", artist.id, page, pageSize)
        val summary = codec.artist(value.getJSONObject("summary")); require(summary.id == artist.id)
        val tracks = codec.tracks(value.getJSONObject("tracks"), page, pageSize)
        return MusicArtistDetail(summary, tracks.items, tracks.total, tracks.hasMore)
    }
    override suspend fun rankingTracks(ranking: MusicRankingSummary, page: Int, pageSize: Int) = codec.tracks(
        detail(PluginCapability.Rankings, "rankingTracks", ranking.id, page, pageSize), page, pageSize)
    override suspend fun homeFeed(playlistLimit: Int, newSongLimit: Int, rankingLimit: Int): MusicHomeFeed {
        require(playlistLimit in 0..100 && newSongLimit in 0..100 && rankingLimit in 0..100)
        val value = JSONObject(call(PluginCapability.HomeFeed, "homeFeed", playlistLimit, newSongLimit, rankingLimit))
        return MusicHomeFeed(codec.list(value, "recommendedPlaylists", playlistLimit, codec::playlist),
            codec.list(value, "newSongs", newSongLimit, codec::track), codec.list(value, "rankings", rankingLimit, codec::ranking))
    }
    override suspend fun accountSummary(): MusicAccountSummary? {
        val result = call(PluginCapability.UserLibrary, "accountSummary")
        return if (result.trim() == "null") null else codec.account(JSONObject(result))
    }
    override suspend fun userPlaylists(page: Int, pageSize: Int) = codec.page(
        catalog(PluginCapability.UserLibrary, "userPlaylists", null, page, pageSize), page, pageSize, codec::playlist)
    override suspend fun savedAlbums(page: Int, pageSize: Int) = codec.page(
        catalog(PluginCapability.UserLibrary, "savedAlbums", null, page, pageSize), page, pageSize, codec::album)
    override suspend fun followedArtists(page: Int, pageSize: Int) = codec.page(
        catalog(PluginCapability.UserLibrary, "followedArtists", null, page, pageSize), page, pageSize, codec::artist)
    override suspend fun authenticationStatus(): MusicAuthenticationState {
        val value = JSONObject(call(PluginCapability.Authentication, "authenticationStatus"))
        return when (value.getString("type")) {
            "notRequired" -> MusicAuthenticationState.NotRequired
            "signedOut" -> MusicAuthenticationState.SignedOut
            "signedIn" -> MusicAuthenticationState.SignedIn(codec.account(value.getJSONObject("account")))
            "expired" -> MusicAuthenticationState.Expired(codec.optionalText(value, "accountId"))
            else -> error("invalid authentication state")
        }
    }
    override suspend fun isFavorite(track: MusicTrack): Boolean {
        checkTrack(track)
        return call(PluginCapability.Favorites, "isFavorite", trackJson(track)).trim().toBooleanStrict()
    }
    override suspend fun setFavorite(track: MusicTrack, favorite: Boolean) {
        checkTrack(track)
        call(PluginCapability.Favorites, "setFavorite", trackJson(track), favorite)
    }
    override suspend fun resolvePlayback(track: MusicTrack, quality: AudioQualityTier) =
        resolveAudio(PluginCapability.Playback, "resolvePlayback", track, quality)
    override suspend fun resolveDownload(track: MusicTrack, quality: AudioQualityTier) =
        resolveAudio(PluginCapability.Download, "resolveDownload", track, quality)
    override suspend fun resolveFallback(track: MusicTrack, quality: AudioQualityTier) =
        resolveAudio(PluginCapability.Resolver, "resolveFallback", track, quality, external = true)

    private suspend fun resolveAudio(capability: PluginCapability, method: String, track: MusicTrack,
        quality: AudioQualityTier, external: Boolean = false): PlaybackResolution {
        if (!external) checkTrack(track)
        val trackArg = trackJson(track)
        val qualityArg = wire(quality.name)
        val invokeAudio = audioInvoker.takeUnless { external }
        val result = if (invokeAudio != null) {
            require(capability in manifest.capabilities && method in capability.methods) { "UNSUPPORTED_OPERATION" }
            invokeAudio(method, JSONArray().put(trackArg).put(qualityArg)).also { PluginWireContract.check(method, it.json) }
        } else {
            val access = if (!external) mediaAccess?.let { runCatching(it).getOrNull() } else null
            PluginInvocationResult(call(capability, method, trackArg, qualityArg), mediaAccess = access)
        }
        val value = JSONObject(result.json)
        return when (value.getString("type")) {
            "localTrack" -> {
                require(method == "resolvePlayback" && !external && PluginCapability.LocalMedia in manifest.capabilities &&
                    value.getString("id") == track.id.value) { "PERMISSION_DENIED" }
                val file = localPlaybackFile?.invoke(track.id.value)
                    ?: return PlaybackResolution.Unavailable("本地文件不存在或无法读取")
                PlaybackResolution.Playable(file.path, requestedQuality = quality, format = file.extension.lowercase(),
                    indexedLocalTrackId = track.id.value)
            }
            "playable" -> {
                val url = value.getString("url")
                val hasCredentialRef = value.has("credential")
                validateMediaUrl(url, external, allowMediaSuffix = !hasCredentialRef)
                val access = if (hasCredentialRef) {
                    require(!external && value.getString("credential") == "active") { "PERMISSION_DENIED" }
                    checkNotNull(result.mediaAccess) { "LOGIN_REQUIRED" }.also { check(it.current()) { "AUTH_EXPIRED" } }
                } else null
                val raw = value.optJSONObject("headers")
                val headers = buildMap {
                    raw?.keys()?.forEach { key ->
                        require(key.lowercase(java.util.Locale.ROOT) !in
                            setOf("host", "connection", "content-length", "transfer-encoding", "proxy-authorization",
                                "proxy-connection", "upgrade", "cookie")) { "forbidden media header" }
                        put(key, raw.getString(key))
                    }
                }
                val expires = codec.optionalLong(value, "expiresAtEpochMs")
                require(expires == null || expires > System.currentTimeMillis())
                PlaybackResolution.Playable(url, headers, quality,
                    actualQuality = codec.optionalText(value, "actualQuality")?.let { text -> AudioQualityTier.entries.first { wire(it.name) == text } },
                    bitrate = codec.optionalLong(value, "bitrate")?.toInt(),
                     format = if (value.has("format")) value.getString("format") else null, expiresAtEpochMs = expires,
                     pluginMediaAccess = access)
            }
            "preview" -> {
                val url = value.getString("url"); validateMediaUrl(url, external)
                PlaybackResolution.Preview(url, codec.optionalLong(value, "durationMs"))
            }
            "loginRequired" -> PlaybackResolution.LoginRequired
            "subscriptionRequired" -> PlaybackResolution.SubscriptionRequired
            "regionRestricted" -> PlaybackResolution.RegionRestricted
            "copyrightRestricted" -> PlaybackResolution.CopyrightRestricted
            "unavailable" -> PlaybackResolution.Unavailable(value.optString("reason").take(512))
            else -> error("invalid playback resolution")
        }
    }
    override suspend fun lyrics(track: MusicTrack): LyricsDocument {
        checkTrack(track)
        val value = JSONObject(call(PluginCapability.Lyrics, "lyrics", trackJson(track)))
        val lines = value.getJSONArray("lines")
        require(lines.length() <= 2000) { "too many lyric lines" }
        val unsynchronized = value.optBoolean("isUnsynchronized", false)
        var syllableCount = 0
        val mapped = (0 until lines.length()).map { index ->
            val line = lines.getJSONObject(index)
            fun lyricText(key: String, owner: JSONObject = line): String? {
                if (!owner.has(key)) return null
                require(owner.opt(key) is String) { "lyric text must be a string" }
                return owner.getString(key).also { require(it.codePointCount(0, it.length) <= 4096) { "lyric text too long" } }
            }
            fun lyricNumber(key: String, owner: JSONObject = line, minimum: Long = 0): Long? {
                if (!owner.has(key)) return null
                val number = owner.getDouble(key)
                require(number.isFinite() && number == kotlin.math.floor(number) &&
                    number >= minimum && number <= 86_400_000) { "invalid lyric timing" }
                return number.toLong()
            }
            val time = requireNotNull(lyricNumber("timeMs"))
            val duration = lyricNumber("durationMs")
            val timing = line.optJSONArray("syllables")
            require(!line.has("syllables") || timing != null) { "syllables must be an array" }
            val count = timing?.length() ?: 0
            syllableCount += count
            require(count <= 512 && syllableCount <= 8000 && (!unsynchronized || count == 0)) { "invalid syllable count" }
            var previousStart = time
            val syllables = List(count) { syllableIndex ->
                val word = requireNotNull(timing).getJSONObject(syllableIndex)
                val start = requireNotNull(lyricNumber("startTimeMs", word, previousStart))
                val end = requireNotNull(lyricNumber("endTimeMs", word, start + 1))
                require(duration == null || end <= time + duration) { "syllable exceeds line duration" }
                previousStart = start
                LyricSyllable(requireNotNull(lyricText("text", word)), start, end)
            }
            LyricLine(timeMs = time, text = requireNotNull(lyricText("text")), durationMs = duration, syllables = syllables,
                timingKind = if (syllables.isEmpty()) LyricTimingKind.LineSynchronized else LyricTimingKind.Precise,
                translation = lyricText("translation")?.takeIf(String::isNotEmpty),
                romanization = lyricText("romanization")?.takeIf(String::isNotEmpty))
        }
        return LyricsDocument(mapped,
            quality = if (syllableCount == 0) LyricQuality.LineSynchronized else LyricQuality.WordSynchronized,
            pseudoTimingAllowed = false, isUnsynchronized = unsynchronized)
    }
    private fun checkTrack(track: MusicTrack) { require(track.id.sourceId == sourceId) { "track belongs to another source" } }
    private fun validateMediaUrl(url: String, external: Boolean, allowMediaSuffix: Boolean = true) {
        PluginResultValidator.validateUrlSyntax(url)
        val uri = java.net.URI(url)
        if (external) require(uri.port in setOf(-1, 80, 443))
        else {
            val suffixes = if (allowMediaSuffix) manifest.mediaDomainSuffixes else emptySet()
            require(uri.scheme == "https" && uri.port in setOf(-1, 443) &&
                PluginPublicDns.matches(uri.host.orEmpty(), manifest.networkDomains, suffixes)) { "PERMISSION_DENIED" }
        }
    }
    private fun trackJson(track: MusicTrack) = JSONObject().put("id", track.id.value).put("title", track.title)
        .put("source", track.id.sourceId.value).put("artists", JSONArray(track.artists.map { artist ->
            JSONObject().put("name", artist.name).apply { artist.id?.takeIf { it.sourceId == sourceId }?.let { put("id", it.value) } }
        })).apply {
            track.durationMs?.let { put("durationMs", it) }
            if (track.id.sourceId == sourceId) track.albumTrackId?.let { put("albumTrackId", it) }
            track.isrc?.takeIf(melox.music.model.TrackIsrc::isValid)?.let { put("isrc", it) }
            track.album?.let { album -> put("album", JSONObject().put("name", album.name).apply {
                album.id?.takeIf { it.sourceId == sourceId }?.let { put("id", it.value) }
            }) }
            put("availability", wire(track.availability.name))
            track.bestQuality?.let { put("bestQuality", wire(it.name)) }
            track.bestBitrate?.let { put("bestBitrate", it) }
        }
    private fun wire(value: String) = value.replaceFirstChar { it.lowercaseChar() }
}
