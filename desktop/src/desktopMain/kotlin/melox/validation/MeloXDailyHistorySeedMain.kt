package melox.validation

import java.io.File
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.runBlocking
import melox.dailyhistory.DailyHistoryStore
import melox.model.SearchSong
import org.json.JSONObject

/**
 * Writes a generated daily-recommendation archive through the production store so the
 * Desktop history replay reads real persisted files. The anonymous account key matches
 * the Desktop entry point when no NetEase cookie is present.
 */
fun main(args: Array<String>) {
    val directory = File(args.single()).absoluteFile
    directory.mkdirs()
    val account = DailyHistoryStore.accountKey("")
    val today = LocalDate.now()
    val previousMonth = YearMonth.from(today).minusMonths(1)
    val dates = listOf(today, previousMonth.atDay(12))
    val songs = (1..3).map { index ->
        SearchSong(
            id = 900_000L + index,
            name = "Generated daily song $index",
            artists = "Generated artist",
            album = "Generated album",
            artworkUrl = null,
            durationMs = 180_000L + index * 1_000L,
        )
    }
    runBlocking {
        val store = DailyHistoryStore(directory)
        for (date in dates) check(store.archive(account, date.toString(), songs)) { "seed archive failed for $date" }
        check(store.listDates(account) == dates.map(LocalDate::toString).sortedDescending()) { "seed listing mismatch" }
    }
    File(directory, "manifest.json").writeText(JSONObject()
        .put("account_key", account)
        .put("today", today.toString())
        .put("previous_month", JSONObject().put("date", previousMonth.atDay(12).toString()))
        .put("songs", songs.size)
        .toString(2))
    println("Seeded ${dates.size} generated daily archives under $account")
}
