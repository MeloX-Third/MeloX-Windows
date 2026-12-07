package melox.plugin

import java.io.File
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.runBlocking
import melox.music.provider.MeloXUnifiedFavorites
import melox.provider.local.LocalLyricsFiles
import melox.provider.local.LocalMediaScanner
import melox.provider.local.LocalMusicRepository
import melox.provider.local.LocalPlaylist
import melox.provider.local.LocalRecognitionCoordinator
import melox.provider.local.LocalTrackRecord
import org.json.JSONArray
import org.json.JSONObject

/** The worker receives catalog data and opaque index IDs. File access stays on the host. */
internal class PluginLocalMedia(private val repository: LocalMusicRepository = LocalMusicRepository()) {
    private class Group(val id: String, val name: String, val records: List<LocalTrackRecord>)

    fun playbackFile(id: String): File? {
        val location = record(id)?.contentUri ?: return null
        return runCatching {
            val uri = URI(location)
            if (uri.scheme != "file" || uri.rawAuthority != null) return null
            File(uri).canonicalFile.takeIf { it.isFile && it.canRead() }
        }.getOrNull()
    }

    fun hostCalls(method: String, args: JSONArray, current: () -> Boolean): (String, JSONObject) -> Any {
        var dispatched = false
        return { operation, input ->
            check(current()) { "CANCELLED" }
            require(!dispatched) { "PERMISSION_DENIED" }
            fun requestedTrack(): String = args.getJSONObject(0).getString("id").also {
                require(input.opt("id") == it) { "PERMISSION_DENIED" }
            }
            when (operation) {
                "localMedia.search" -> {
                    require(method == "search") { "PERMISSION_DENIED" }
                    dispatched = true
                    search(input)
                }
                "localMedia.lyrics" -> {
                    require(method == "lyrics") { "PERMISSION_DENIED" }
                    dispatched = true
                    lyrics(requestedTrack())
                }
                "localMedia.isFavorite", "localMedia.setFavorite" -> {
                    require(operation == "localMedia.$method") { "PERMISSION_DENIED" }
                    val id = requestedTrack()
                    dispatched = true
                    if (method == "isFavorite") record(id)?.isFavorite == true
                    else {
                        val favorite = args.get(1) as Boolean
                        require(input.opt("favorite") == favorite) { "PERMISSION_DENIED" }
                        repository.transaction {
                            check(current()) { "CANCELLED" }
                            require(record(id) != null) { "NOT_FOUND" }
                            repository.setFavorite(id, favorite)
                        }
                        JSONObject.NULL
                    }
                }
                "localMedia.playlist" -> {
                    require(method in playlistMethods) { "PERMISSION_DENIED" }
                    dispatched = true
                    repository.transaction {
                        check(current()) { "CANCELLED" }
                        playlists(method, args)
                    }
                }
                "localMedia.albums", "localMedia.artists" -> {
                    val albums = operation == "localMedia.albums"
                    val methods = if (albums) albumMethods else artistMethods
                    require(method in methods) { "PERMISSION_DENIED" }
                    dispatched = true
                    groups(method, args, albums)
                }
                "localMedia.scan" -> {
                    require(method == "uiAction") { "PERMISSION_DENIED" }
                    dispatched = true
                    val before = repository.tracks().mapTo(hashSetOf()) { it.fileKey }
                    val after = runBlocking { LocalMediaScanner(repository).scanAll() }.mapTo(hashSetOf()) { it.fileKey }
                    JSONObject().put("total", after.size).put("added", (after - before).size)
                        .put("updated", (after intersect before).size).put("removed", (before - after).size)
                }
                "localMedia.recognize" -> {
                    val scope = if (method == "uiAction") args.getJSONObject(0).optJSONObject("scope") else null
                    require(scope?.optString("type") == "track" && input.opt("id") == scope.optString("id")) { "PERMISSION_DENIED" }
                    val id = requireNotNull(scope).getString("id")
                    require(record(id) != null) { "NOT_FOUND" }
                    dispatched = true
                    val matched = runBlocking { LocalRecognitionCoordinator(repository).recognize(id) }.matched
                    JSONObject().put("matched", matched != null).apply {
                        if (matched != null) {
                            put("title", matched.name.take(512))
                            put("artists", matched.artists.take(512))
                            matched.album.takeIf(String::isNotBlank)?.let { put("album", it.take(512)) }
                        }
                    }
                }
                else -> error("UNSUPPORTED_OPERATION")
            }
        }
    }

    private fun record(id: String): LocalTrackRecord? = if (localId.matches(id)) repository.track(id) else null

    private fun search(input: JSONObject): JSONObject {
        val keyword = (input.opt("query") as? String)?.takeIf { it.length <= 1024 }?.trim() ?: error("INVALID_ARGUMENT")
        fun positiveInt(key: String): Int {
            val number = (input.opt(key) as? Number)?.toDouble() ?: error("INVALID_ARGUMENT")
            val value = number.toInt()
            require(value > 0 && value.toDouble() == number) { "INVALID_ARGUMENT" }
            return value
        }
        val matches = repository.tracks().filter { record ->
            listOf(record.recognizedTitle, record.recognizedArtist, record.recognizedAlbum,
                record.title, record.displayName, record.artist, record.album).any { it?.contains(keyword, true) == true }
        }
        return page(matches, positiveInt("page"), positiveInt("pageSize"), ::track)
    }

    private fun lyrics(id: String): JSONObject {
        val lines = JSONArray()
        val result = JSONObject().put("lines", lines)
        val record = record(id) ?: return result
        val document = record.cachedLyrics ?: LocalLyricsFiles.read(record.contentUri) ?: return result
        result.put("isUnsynchronized", document.isUnsynchronized)
        var bytes = 0
        var syllables = 0
        for (line in document.lines.sortedBy { it.timeMs }.take(2000)) {
            if (line.timeMs !in 0..86_400_000) continue
            val duration = line.durationMs?.takeIf { it in 0..86_400_000 }
            val entry = JSONObject().put("timeMs", line.timeMs).put("text", line.text.take(4096))
                .put("durationMs", duration).put("translation", line.translation?.take(4096))
                .put("romanization", line.romanization?.take(4096))
            if (!document.isUnsynchronized) {
                val words = line.syllables.filter {
                    it.startTimeMs >= line.timeMs && it.endTimeMs > it.startTimeMs && it.endTimeMs <= 86_400_000 &&
                        (duration == null || it.endTimeMs <= line.timeMs + duration)
                }.sortedBy { it.startTimeMs }.take(minOf(512, 8000 - syllables))
                if (words.isNotEmpty()) {
                    entry.put("syllables", JSONArray(words.map {
                        JSONObject().put("text", it.text.take(4096)).put("startTimeMs", it.startTimeMs).put("endTimeMs", it.endTimeMs)
                    }))
                    syllables += words.size
                }
            }
            val size = entry.toString().toByteArray(Charsets.UTF_8).size + 1
            if (bytes + size > 120 * 1024) break
            bytes += size
            lines.put(entry)
        }
        return result
    }

    private fun playlists(method: String, args: JSONArray): Any {
        val playlists = repository.playlists().filter { it.id != MeloXUnifiedFavorites.PlaylistId }
        fun lookup(index: Int = 0) = playlists.firstOrNull { it.id == args.getString(index) } ?: error("NOT_FOUND")
        fun name(index: Int) = args.getString(index).trim().also { require(it.isNotEmpty() && it.length <= 4096) }
        return when (method) {
            "playlists", "writablePlaylists" -> page(playlists, args.getInt(0), args.getInt(1), ::summary)
            "searchPlaylists" -> page(playlists.filter { it.name.contains(args.getString(0).trim(), true) },
                args.getInt(1), args.getInt(2), ::summary)
            "playlistDetail" -> {
                val playlist = lookup()
                val indexed = repository.tracks().associateBy { it.fileKey }
                val members = playlist.trackKeys.distinct().mapNotNull(indexed::get)
                val tracks = page(members, args.getInt(1), args.getInt(2), ::track)
                val items = tracks.getJSONArray("items")
                val ids = JSONArray(List(items.length()) { items.getJSONObject(it).getString("id") })
                JSONObject().put("summary", summary(playlist).put("trackCount", members.size)).put("tracks", tracks).put("memberIds", ids)
            }
            "createPlaylist" -> LocalPlaylist(UUID.randomUUID().toString(), name(0), emptyList()).also(repository::savePlaylist).let(::summary)
            "renamePlaylist" -> lookup().let { repository.savePlaylist(it.copy(name = name(1))); JSONObject.NULL }
            "deletePlaylist" -> lookup().let { repository.removePlaylist(it.id); JSONObject.NULL }
            "addTrackToPlaylist" -> {
                val playlist = lookup(1)
                val id = args.getJSONObject(0).getString("id")
                require(record(id) != null) { "NOT_FOUND" }
                if (id !in playlist.trackKeys) repository.savePlaylist(playlist.copy(trackKeys = playlist.trackKeys + id))
                JSONObject.NULL
            }
            "removePlaylistMember" -> lookup().let {
                repository.savePlaylist(it.copy(trackKeys = it.trackKeys.filterNot { key -> key == args.getString(1) }))
                JSONObject.NULL
            }
            "movePlaylistMember" -> lookup().let {
                val members = it.trackKeys.toMutableList()
                val member = args.getString(1)
                val anchor = args.getString(2)
                require(member != anchor && members.count { it == member } == 1 && members.count { it == anchor } == 1) { "INVALID_ARGUMENT" }
                members.remove(member)
                members.add(members.indexOf(anchor) + if (args.getBoolean(3)) 0 else 1, member)
                repository.savePlaylist(it.copy(trackKeys = members))
                JSONObject.NULL
            }
            else -> error("UNSUPPORTED_OPERATION")
        }
    }

    private fun groups(method: String, args: JSONArray, albums: Boolean): JSONObject {
        val grouped = linkedMapOf<String, MutableList<LocalTrackRecord>>()
        for (record in repository.tracks()) {
            val names = if (albums) listOf(album(record)).filter(String::isNotBlank)
                else artist(record).split(artistSeparator).map(String::trim).filter(String::isNotEmpty).distinct()
            for (name in names) grouped.getOrPut(name) { mutableListOf() }.add(record)
        }
        val type = if (albums) "album" else "artist"
        val groups = grouped.map { (name, records) -> Group(PluginPackageTrust.sha256("$type:$name".toByteArray()), name, records) }
            .sortedBy { it.name.lowercase() }
        fun encode(group: Group): JSONObject = JSONObject().put("id", group.id).apply {
            if (albums) put("title", group.name.take(512)).put("trackCount", group.records.size)
                .put("artists", JSONArray(group.records.map(::artist).distinct().take(16).map { JSONObject().put("name", it.take(256)) }))
            else put("name", group.name.take(512)).put("songCount", group.records.size)
                .put("albumCount", group.records.map(::album).filter(String::isNotBlank).distinct().size)
        }
        val query = args.getString(0).trim()
        val number = args.getInt(1)
        val size = args.getInt(2)
        if (method.startsWith("search")) {
            val matches = groups.filter { group -> group.name.contains(query, true) ||
                (albums && group.records.any { artist(it).contains(query, true) }) }
            return page(matches, number, size, ::encode)
        }
        val group = groups.firstOrNull { it.id == query } ?: error("NOT_FOUND")
        return JSONObject().put("summary", encode(group)).put("tracks", page(group.records, number, size, ::track))
    }

    private fun album(record: LocalTrackRecord) = (record.recognizedAlbum ?: record.album).trim()
    private fun artist(record: LocalTrackRecord) = (record.recognizedArtist ?: record.artist).trim().ifBlank { "未知歌手" }

    private fun track(record: LocalTrackRecord) = JSONObject().put("id", record.fileKey)
        .put("title", (record.recognizedTitle ?: record.title).ifBlank { record.displayName }.ifBlank { "未知歌曲" }.take(512))
        .put("artists", JSONArray().put(JSONObject().put("name", artist(record).take(256))))
        .apply {
            album(record).takeIf(String::isNotBlank)?.let { put("album", JSONObject().put("name", it.take(256))) }
            record.durationMs.takeIf { it in 1..86_400_000 }?.let { put("durationMs", it) }
        }

    private fun summary(playlist: LocalPlaylist) = JSONObject().put("id", playlist.id).put("title", playlist.name.take(4096))
        .put("trackCount", playlist.trackKeys.size).put("isEditable", true)

    private fun <T> page(records: List<T>, page: Int, size: Int, encode: (T) -> JSONObject): JSONObject {
        require(page > 0 && size in 1..100) { "INVALID_ARGUMENT" }
        val offset = ((page.toLong() - 1) * size).coerceAtMost(records.size.toLong()).toInt()
        val items = records.drop(offset).take(size).map(encode)
        return JSONObject().put("items", JSONArray(items)).put("page", page).put("pageSize", size)
            .put("total", records.size).put("hasMore", offset + items.size < records.size)
    }

    private companion object {
        // Desktop's scanner uses 24 hex digits. Accept full-length IDs in imported indexes too.
        val localId = Regex("(?:[0-9a-f]{24}|[0-9a-f]{64})")
        val artistSeparator = Regex("\\s*(?:/|、|&|,|;|；)\\s*")
        val albumMethods = setOf("searchAlbums", "albumDetail")
        val artistMethods = setOf("searchArtists", "artistDetail")
        val playlistMethods = setOf("playlists", "writablePlaylists", "searchPlaylists", "playlistDetail", "createPlaylist",
            "renamePlaylist", "deletePlaylist", "addTrackToPlaylist", "removePlaylistMember", "movePlaylistMember")
    }
}
