package melox.library

import kotlin.test.*

class NeteaseLikedReconciliationTest {
    @Test fun mergeKeepsPlaylistOrderAndAppendsLikeOnlyIds() {
        assertEquals(listOf(3L, 1L, 2L, 9L), mergeLikedSongIds(likeIds = listOf(1, 2, 9), playlistIds = listOf(3, 1, 2)))
        assertEquals(listOf(1L, 2L), mergeLikedSongIds(likeIds = listOf(1, 2), playlistIds = emptyList()))
    }

    private fun song(id: Long) = melox.model.SearchSong(id, "Song $id", "Artist", "Album", null)
    @Test fun playlistDetailRestoresCachedTracksOnlyWhileServerCountProvesGap() {
        val summary = NeteasePlaylistSummary(7, "Playlist", null, 3, "Me")
        val cached = NeteasePlaylistDetail(summary, listOf(song(1), song(2), song(3)))
        val fresh = NeteasePlaylistDetail(summary, listOf(song(1), song(2)))
        assertEquals(listOf(1L, 2L, 3L), reconcilePlaylistDetail(fresh, cached).songs.map { it.id })

        val shrunk = NeteasePlaylistDetail(summary.copy(trackCount = 2), listOf(song(1), song(2)))
        assertEquals(listOf(1L, 2L), reconcilePlaylistDetail(shrunk, cached).songs.map { it.id })
        assertEquals(listOf(1L), reconcilePlaylistDetail(NeteasePlaylistDetail(summary.copy(trackCount = 1), listOf(song(1))), null)
            .songs.map { it.id })
    }
}
