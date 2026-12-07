package melox.music

import kotlinx.coroutines.runBlocking
import melox.music.model.MusicPlaylistDetail
import melox.music.model.MusicPlaylistSummary
import melox.music.model.MusicResourceId
import melox.music.model.MusicSource
import melox.music.model.MusicTrack
import melox.music.model.ProviderTrackMetadata
import melox.music.model.SourceId
import melox.music.provider.PlaylistCapability
import melox.music.provider.containsNativeTrack
import melox.music.provider.loadAllPlaylistTracks
import melox.plugin.PluginCapability
import melox.plugin.PluginManifest
import melox.plugin.PluginMusicProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ProviderCollectionPagingTest {
    @Test fun pluginMemberMutationsAddressTheOccurrenceReturnedByPaging() = runBlocking<Unit> {
        val source = requireNotNull(SourceId.parse("plugin:example.members"))
        val playlist = MusicPlaylistSummary(MusicResourceId(source, "list"), "List", isEditable = true)
        val members = mutableListOf("first", "second")
        val track = """{"id":"same-track","title":"Track","artists":[{"name":"Artist"}]}"""
        val manifest = PluginManifest(source, "Test", "1.0.0", 1, "index.js", setOf(
            PluginCapability.Playlists, PluginCapability.PlaylistRemoveMember, PluginCapability.PlaylistReorder,
        ), emptySet())
        var writes = 0
        val provider = PluginMusicProvider(manifest) { method, args ->
            assertEquals("list", args.getString(0))
            when (method) {
                "playlistDetail" -> {
                    val page = args.getInt(1)
                    val member = members[page - 1]
                    assertEquals(1, args.getInt(2))
                    """{"summary":{"id":"list","title":"List","isEditable":true},"tracks":{"page":$page,"pageSize":1,"hasMore":${page < members.size},"total":${members.size},"items":[$track]},"memberIds":["$member"]}"""
                }
                "movePlaylistMember" -> {
                    writes++
                    assertEquals("second", args.getString(1))
                    assertEquals("first", args.getString(2))
                    assertEquals(true, args.getBoolean(3))
                    members.removeAt(1).also { members.add(0, it) }
                    "null"
                }
                "removePlaylistMember" -> {
                    writes++
                    assertEquals("second", args.getString(1))
                    members.removeAt(0)
                    "null"
                }
                else -> error("Unexpected playlist operation $method")
            }
        }

        val before = provider.loadAllPlaylistTracks(playlist, pageSize = 1)
        assertEquals(listOf("same-track", "same-track"), before.tracks.map { it.id.value })
        val (first, second) = requireNotNull(before.memberIds)
        assertFailsWith<IllegalArgumentException> {
            provider.movePlaylistMember(before.summary.copy(isEditable = false), second, first, before = true)
        }
        val foreign = before.summary.copy(id = MusicResourceId(MusicSource.Netease, "list"))
        assertFailsWith<IllegalArgumentException> { provider.removePlaylistMember(foreign, second) }
        assertEquals(0, writes)

        provider.movePlaylistMember(before.summary, second, first, before = true)
        val reordered = provider.loadAllPlaylistTracks(playlist, pageSize = 1)
        assertEquals(listOf(second, first), reordered.memberIds)
        provider.removePlaylistMember(reordered.summary, requireNotNull(reordered.memberIds).first())
        val remaining = provider.loadAllPlaylistTracks(playlist, pageSize = 1)
        assertEquals(listOf(first), remaining.memberIds)
        assertEquals("same-track", remaining.tracks.single().id.value)
        assertEquals(2, writes)
    }

    @Test fun pluginPlaylistPreservesMemberIdsForRepeatedTracksAcrossPages() = runBlocking<Unit> {
        val source = requireNotNull(melox.music.model.SourceId.parse("plugin:example.members"))
        val playlist = MusicPlaylistSummary(MusicResourceId(source, "list"), "List", isEditable = true)
        val track = MusicTrack(MusicResourceId(source, "track"), "Track", emptyList())
        var secondMember: String? = "second"
        val provider = object : PlaylistCapability {
            override suspend fun playlistDetail(playlist: MusicPlaylistSummary, page: Int, pageSize: Int): MusicPlaylistDetail {
                assertEquals(100, pageSize)
                val member = if (page == 1) "first" else secondMember
                return MusicPlaylistDetail(playlist, listOf(track), 2, page == 1, member?.let(::listOf))
            }
        }
        val result = provider.loadAllPlaylistTracks(playlist)
        assertEquals(listOf(track, track), result.tracks)
        assertEquals(listOf("first", "second"), melox.music.provider.MeloXLegacyUiBridge.playlistDetail(result).songs.map { it.playlistMemberId })
        secondMember = null
        assertEquals(null, provider.loadAllPlaylistTracks(playlist).memberIds)
        secondMember = "first"
        assertFailsWith<IllegalStateException> { provider.loadAllPlaylistTracks(playlist) }
    }

    @Test fun pluginPlaylistPagesAndNativeIdentityRemainProviderScoped() = runBlocking {
        val source = requireNotNull(melox.music.model.SourceId.parse("plugin:example.paging"))
        val playlist = MusicPlaylistSummary(MusicResourceId(source, "list"), "Plugin list")
        val first = MusicTrack(MusicResourceId(source, "first"), "First", emptyList())
        val target = first.copy(id = MusicResourceId(source, "target"))
        val provider = object : PlaylistCapability {
            override suspend fun playlistDetail(playlist: MusicPlaylistSummary, page: Int, pageSize: Int) =
                MusicPlaylistDetail(playlist, if (page == 1) listOf(first) else listOf(target), 2, page == 1)
        }
        assertEquals(listOf(first, target), provider.loadAllPlaylistTracks(playlist, pageSize = 1).tracks)
        assertEquals(true, provider.containsNativeTrack(playlist, target))
        assertFailsWith<IllegalArgumentException> {
            provider.containsNativeTrack(playlist, target.copy(id = MusicResourceId(MusicSource.Netease, "target")))
        }
        val song = melox.music.provider.MeloXLegacyUiBridge.track(target)
        assertEquals(null, song.neteaseSongId)
        assertEquals(null, song.copy(id = 123).neteaseSongId)
    }

    private val playlist = MusicPlaylistSummary(MusicResourceId(MusicSource.YouTubeMusic, "list"), "List")
    private fun track(entry: String?) = MusicTrack(MusicResourceId(MusicSource.YouTubeMusic, "video"), "Video", emptyList(),
        providerMetadata = ProviderTrackMetadata.YouTube("video", entry))

    @Test fun youtubePlaylistKeepsRepeatedVideoMembershipsAcrossPages() = runBlocking {
        val pages = listOf(listOf(track("first"), track("second")), listOf(track(null)))
        val provider = object : PlaylistCapability {
            override suspend fun playlistDetail(playlist: MusicPlaylistSummary, page: Int, pageSize: Int) =
                MusicPlaylistDetail(playlist, pages[page - 1], if (page == 2) 3 else null, page < 2)
        }
        val loaded = provider.loadAllPlaylistTracks(playlist, pageSize = 2)
        assertEquals(pages.flatten(), loaded.tracks)
        assertEquals(3, loaded.summary.trackCount)
        assertEquals(false, loaded.hasMore)
    }

    @Test fun youtubeEmptyIntermediatePageIsNotPresentedAsACompletePlaylist() = runBlocking<Unit> {
        val provider = object : PlaylistCapability {
            override suspend fun playlistDetail(playlist: MusicPlaylistSummary, page: Int, pageSize: Int) =
                MusicPlaylistDetail(playlist, if (page == 1) listOf(track("first")) else emptyList(), null, true)
        }
        assertFailsWith<IllegalStateException> { provider.loadAllPlaylistTracks(playlist, pageSize = 2) }
    }

    @Test fun favoriteLookupFollowsExplicitContinuationEvenForAnUnderfilledPage() = runBlocking {
        val target = track("target").copy(id = MusicResourceId(MusicSource.YouTubeMusic, "target"))
        val provider = object : PlaylistCapability {
            override suspend fun playlistDetail(playlist: MusicPlaylistSummary, page: Int, pageSize: Int) =
                MusicPlaylistDetail(playlist, if (page == 1) listOf(track("first")) else listOf(target), null, page == 1)
        }
        assertEquals(true, provider.containsNativeTrack(playlist, target))
    }

    @Test fun favoriteLookupRejectsEmptyPageThatStillHasAContinuation() = runBlocking<Unit> {
        val target = track("target").copy(id = MusicResourceId(MusicSource.YouTubeMusic, "target"))
        val provider = object : PlaylistCapability {
            override suspend fun playlistDetail(playlist: MusicPlaylistSummary, page: Int, pageSize: Int) =
                MusicPlaylistDetail(playlist, emptyList(), null, true)
        }
        assertFailsWith<IllegalStateException> { provider.containsNativeTrack(playlist, target) }
    }
}
