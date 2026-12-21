package melox.library

/**
 * Same guard for a playlist detail page: only restore cached tracks while the
 * server's trackCount still exceeds what the fresh page contains.
 */
fun reconcilePlaylistDetail(
    fresh: NeteasePlaylistDetail,
    cached: NeteasePlaylistDetail?,
): NeteasePlaylistDetail {
    val cachedSongs = cached?.songs.orEmpty()
    if (cachedSongs.isEmpty() || fresh.songs.size >= cachedSongs.size) return fresh
    if (fresh.summary.trackCount <= fresh.songs.size) return fresh
    val present = fresh.songs.mapTo(HashSet(fresh.songs.size)) { it.id }
    val missing = cachedSongs.filterNot { it.id in present }
    if (missing.isEmpty()) return fresh
    return fresh.copy(songs = fresh.songs + missing)
}
