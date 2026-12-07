package melox.ui.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import melox.dailyhistory.DailyHistoryStore
import melox.model.SearchSong
import melox.playback.PlaybackCommands

@Composable
internal fun MeloXDesktopDailyHistory(onBack: () -> Unit) {
    val session = melox.account.rememberNeteaseSessionStore()
    val account = DailyHistoryStore.accountKey(session.cookie)
    var dates by remember(account) { mutableStateOf<List<String>>(emptyList()) }
    var selected by remember(account) { mutableStateOf<String?>(melox.dailyhistory.MeloXDailyClock.todayKey()) }
    var detailOpen by remember(account) { mutableStateOf(false) }
    var month by remember(account) { mutableStateOf(java.time.YearMonth.now()) }
    var songs by remember(account, selected) { mutableStateOf<List<SearchSong>>(emptyList()) }
    var loading by remember(account, selected) { mutableStateOf(true) }
    var error by remember(account, selected) { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var action by remember(account, selected) { mutableStateOf<SearchSong?>(null) }
    var anchor by remember { mutableStateOf<androidx.compose.ui.unit.IntOffset?>(null) }
    val queue by PlaybackCommands.queue.collectAsState()
    val playback by melox.playback.MeloXPlaybackOutput.state.collectAsState()
    LaunchedEffect(account, selected, retry) {
        songs = emptyList()
        error = null
        val date = selected
        loading = true
        try {
            dates = DailyHistoryStore.instance.listDates(account)
            if (date != null && date in dates) {
                val entry = DailyHistoryStore.instance.read(account, date)
                songs = entry?.songs.orEmpty()
                if (entry == null) error = desktopPlatformString("daily-history-unreadable")
            } else if (date != null && selected != null &&
                melox.dailyhistory.MeloXDailyClock.parseKey(date)?.let(java.time.YearMonth::from) == month) {
                // A visible month without an archive keeps a neutral hint instead of stale songs.
                selected = null
                detailOpen = false
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: desktopPlatformString("daily-history-unreadable") }
        finally { loading = false }
    }
    if (detailOpen && selected != null) {
        MeloXDesktopCollectionDetail(
            kind = desktopPlatformString("daily-history"), title = selected.orEmpty(), subtitle = null,
            metadata = desktopFormat("ui.common.song_count", songs.size), description = null,
            artworkUrl = songs.firstOrNull()?.artworkUrl, songs = songs, loading = loading, error = error,
            playingId = queue.songs.getOrNull(queue.index)?.id, isPlaying = playback.isPlaying,
            onBack = { detailOpen = false },
            onPlayAll = { songs.firstOrNull()?.let { PlaybackCommands.playQueue(songs, it.id) } },
            onShuffle = { songs.shuffled().let { shuffled -> shuffled.firstOrNull()?.let { PlaybackCommands.playQueue(shuffled, it.id) } } },
            onRetry = { retry++ }, onSong = { PlaybackCommands.playQueue(songs, it.id) },
            onMore = { action = it }, onMenuAnchor = { anchor = it }, tag = "desktop-daily-history-detail")
        action?.let { MeloXDesktopSongMenu(it, { action = null }, anchor) }
        return
    }
    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().background(melox.ui.theme.MeloXColors.pageBackground())
        .desktopPromotedDragScroll(scroll).testTag("desktop-daily-history"),
        state = scroll, contentPadding = PaddingValues(34.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { DesktopDialogButton("ui.common.back", onClick = onBack) }
        item { Text(desktopPlatformString("daily-history"), style = MaterialTheme.typography.headlineLarge) }
        item {
            DesktopDailyHistoryCalendar(month, dates, selected, onMonth = {
                month = it
                selected = melox.dailyhistory.MeloXDailyClock.selectionForMonth(it, selected,
                    today = melox.dailyhistory.MeloXDailyClock.today(), dates = dates)
            }, onDate = { selected = it })
        }
        when {
            loading -> item { CircularProgressIndicator() }
            error != null -> item {
                Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                DesktopDialogButton("ui.common.retry", onClick = { retry++ })
            }
            dates.isEmpty() -> item { Text(desktopPlatformString("daily-history-empty")) }
            dates.none { melox.dailyhistory.MeloXDailyClock.parseKey(it)?.let(java.time.YearMonth::from) == month } -> item {
                Text(desktopPlatformString("daily-history-empty-month"), Modifier.testTag("daily-history-empty-month"))
            }
            selected != null && selected !in dates -> item {
                Text(desktopPlatformString("daily-history-empty-day"), Modifier.testTag("daily-history-empty-day"))
            }
            songs.isNotEmpty() -> {
                item {
                    Text(selected.orEmpty(), style = MaterialTheme.typography.titleMedium)
                    Text(desktopFormat("ui.common.song_count", songs.size))
                    TextButton(onClick = { detailOpen = true }, modifier = Modifier.testTag("daily-history-open-playlist")) {
                        Text(desktopPlatformString("daily-history-open-playlist"))
                    }
                }
                items(songs, key = { "${it.providerTrack?.id}:${it.id}" }) { song ->
                    Column(Modifier.fillMaxWidth().testTag("daily-history-preview-song:${song.id}")
                        .clickable { PlaybackCommands.playQueue(songs, song.id) }.padding(12.dp)) {
                        Text(song.name)
                        Text(listOf(song.artists, song.album).filter(String::isNotBlank).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            else -> items(dates.filter { melox.dailyhistory.MeloXDailyClock.parseKey(it)?.let(java.time.YearMonth::from) == month }, key = { it }) { date ->
                Text(date, Modifier.fillMaxWidth().testTag("daily-history-date:$date")
                    .clickable(role = androidx.compose.ui.semantics.Role.Button) { selected = date }.padding(16.dp))
            }
        }
    }
}

@Composable
private fun DesktopDailyHistoryCalendar(month: java.time.YearMonth, dates: List<String>,
    selected: String?,
    onMonth: (java.time.YearMonth) -> Unit, onDate: (String) -> Unit) {
    val locale = melox.settings.MeloXAppLanguage.locale
    val today = melox.dailyhistory.MeloXDailyClock.today()
    val archived = dates.toSet()
    Column(Modifier.widthIn(max = 560.dp).testTag("daily-history-calendar"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            TextButton(onClick = { onMonth(month.minusMonths(1)) }, modifier = Modifier.testTag("daily-history-previous-month")) {
                Text("‹", style = MaterialTheme.typography.titleLarge)
            }
            Text(month.format(java.time.format.DateTimeFormatter.ofPattern("LLLL yyyy", locale)), Modifier.weight(1f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            TextButton(onClick = { onMonth(java.time.YearMonth.from(today)); onDate(today.toString()) },
                modifier = Modifier.testTag("daily-history-today")) { Text(desktopPlatformString("daily-history-today")) }
            TextButton(onClick = { onMonth(month.plusMonths(1)) }, modifier = Modifier.testTag("daily-history-next-month")) {
                Text("›", style = MaterialTheme.typography.titleLarge)
            }
        }
        Row(Modifier.fillMaxWidth()) {
            java.time.DayOfWeek.entries.forEach { day -> Text(day.getDisplayName(java.time.format.TextStyle.SHORT, locale),
                Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center) }
        }
        melox.dailyhistory.MeloXDailyClock.monthCells(month).chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth()) {
                week.forEach { date ->
                    Box(Modifier.weight(1f).height(52.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                        if (date != null) {
                            val key = date.toString()
                            TextButton(onClick = { onDate(key) },
                                colors = ButtonDefaults.textButtonColors(containerColor = if (selected == key)
                                    MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent),
                                enabled = key in archived,
                                modifier = Modifier.testTag("daily-history-calendar-date:$key")) {
                                Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                    Text(date.dayOfMonth.toString(), fontWeight = if (date == today) androidx.compose.ui.text.font.FontWeight.Bold else null)
                                    Text(if (key in archived) "•" else " ", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
