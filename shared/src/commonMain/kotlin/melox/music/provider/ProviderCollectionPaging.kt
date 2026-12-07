package melox.music.provider

import melox.music.model.MusicPlaylistDetail
import melox.music.model.MusicPlaylistSummary
import melox.music.model.MusicTrack
import melox.music.model.MusicSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Do not infer "not liked" from a partial first page or silently truncated library. */
internal suspend fun PlaylistCapability.containsNativeTrack(playlist: MusicPlaylistSummary, track: MusicTrack): Boolean {
    require(playlist.id.sourceId == track.id.sourceId)
    var count = 0L
    val signatures = mutableSetOf<List<String>>()
    for (page in 1..1_000) {
        currentCoroutineContext().ensureActive()
        val loaded = playlistDetail(playlist, page, 100)
        if (loaded.tracks.any { it.id == track.id }) return true
        val ids = loaded.tracks.map { it.id.value }
        if (ids.isNotEmpty()) check(signatures.add(ids)) { "音源重复返回同一页，无法确认喜爱状态" }
        count += ids.size
        if (loaded.hasMore == true) {
            check(ids.isNotEmpty()) { "喜爱曲库尚未完整读取，未更改喜爱状态" }
            continue
        }
        if (loaded.hasMore == false) return false
        if (loaded.total != null && count >= loaded.total) return false
        check(ids.isNotEmpty() || loaded.total == null) { "喜爱曲库尚未完整读取，未更改喜爱状态" }
        if (ids.isEmpty() || loaded.total == null && ids.size < 100) return false
    }
    error("喜爱曲库过大，尚未完整读取，未更改喜爱状态")
}

/** Loads all available pages without assuming a provider's first-page limit is the total. */
suspend fun PlaylistCapability.loadAllPlaylistTracks(
    playlist: MusicPlaylistSummary,
    pageSize: Int = 200,
): MusicPlaylistDetail {
    val size = if (playlist.id.sourceId.builtIn == null) pageSize.coerceAtMost(100) else pageSize
    val first = playlistDetail(playlist, page = 1, pageSize = size)
    val tracks = first.tracks.toMutableList()
    val members = first.memberIds?.toMutableList()
    val seenMembers = members?.toMutableSet()
    var completeMembership = members != null
    var target = maxOf(
        first.total ?: 0L,
        first.summary.trackCount?.toLong() ?: 0L,
        tracks.size.toLong(),
    )
    var page = 2
    var hasMore = first.hasMore
    // These services expose independently editable playlist entries, including
    // multiple entries pointing at the same track.
    val preserveMemberships = members != null || playlist.id.sourceId.builtIn in setOf(MusicSource.YouTubeMusic, MusicSource.Jellyfin)
    check(members == null || members.size == tracks.size && seenMembers?.size == members.size) { "歌单成员标识无效" }
    while ((hasMore ?: (tracks.size < target)) && page <= 100) {
        currentCoroutineContext().ensureActive()
        val before = tracks.size
        val next = playlistDetail(playlist, page = page, pageSize = size)
        hasMore = next.hasMore
        target = maxOf(target, next.total ?: 0L, next.summary.trackCount?.toLong() ?: 0L)
        if (completeMembership && next.tracks.isNotEmpty()) {
            val nextMembers = next.memberIds
            if (nextMembers == null) completeMembership = false
            else {
                check(nextMembers.size == next.tracks.size && nextMembers.all(requireNotNull(seenMembers)::add)) { "歌单成员标识无效" }
                requireNotNull(members).addAll(nextMembers)
            }
        }
        tracks += next.tracks
        if (!preserveMemberships) {
            val distinct = tracks.distinctBy { it.id }
            tracks.clear()
            tracks += distinct
        }
        if (tracks.size == before || next.tracks.isEmpty()) {
            check(!preserveMemberships || hasMore != true) { "歌单尚未完整读取" }
            break
        }
        page++
    }
    check(!preserveMemberships || hasMore != true) { "歌单尚未完整读取" }
    return first.copy(
        summary = first.summary.copy(trackCount = tracks.size),
        tracks = tracks,
        total = maxOf(first.total ?: 0L, tracks.size.toLong()).takeIf { it > 0L },
        hasMore = hasMore,
        memberIds = members?.takeIf { completeMembership && it.size == tracks.size },
    )
}
