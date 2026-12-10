package melox.download

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import melox.lyrics.LrcLyricsParser
import melox.lyrics.LyricsDocument
import melox.music.model.MusicArtistRef
import melox.music.model.MusicResourceId
import melox.music.model.MusicSource
import melox.music.model.MusicTrack
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadedLyricsPersistenceTest {
    @Test fun synchronizedLyricsRetainExplicitPseudoTimingPolicy() {
        val store = MeloXDownloadStore.instance()
        val timed = LrcLyricsParser.parse("[00:01.00]Timed line")
        for (allowed in listOf(true, false)) {
            val original = timed.copy(pseudoTimingAllowed = allowed)
            val restored = store.decodeLyrics(JSONObject(store.encodeLyrics(original).toString()))
            assertEquals(allowed, restored.pseudoTimingAllowed)
            assertFalse(restored.isUnsynchronized)
            assertEquals(original.lines, restored.lines)
        }
    }
    @Test fun downloadedPlainLyricsRemainUntimedAfterJsonRoundTripAndOldFilesRemainReadable() {
        val store = MeloXDownloadStore.instance()
        val plain = LrcLyricsParser.parse("First line\nSecond line")
        val reopened = store.decodeLyrics(JSONObject(store.encodeLyrics(plain).toString()))
        assertTrue(reopened.isUnsynchronized)
        assertFalse(reopened.pseudoTimingAllowed)
        assertNull(reopened.highlightedIndex(10_000))
        assertEquals(listOf("First line", "Second line"), reopened.lines.map { it.text })

        val old = store.decodeLyrics(JSONObject("""{"lines":[{"timeMs":1000,"text":"timed"}]}"""))
        assertFalse(old.isUnsynchronized)
        assertEquals(0, old.highlightedIndex(1_000))
    }

    @Test fun downloadedLyricsUseVersionedAtomicFilesAndIgnoreEmptyOrFailedLoads() = runBlocking {
        val directory = Files.createTempDirectory("downloaded-lyrics").toFile()
        try {
            val target = directory.resolve("song.lyrics.json")
            target.writeText("""{"lines":[{"timeMs":0,"text":"stale"}]}""")
            val track = MusicTrack(
                id = MusicResourceId(MusicSource.Netease, "42"),
                title = "Song",
                artists = listOf(MusicArtistRef(name = "Artist")),
            )
            val fresh = LrcLyricsParser.parse("[00:01.00]Fresh line\n[00:03.00]Second line")
            assertTrue(DownloadedLyrics.save(track, target) { fresh })
            assertEquals(1, JSONObject(target.readText()).optInt("version"))
            val restored = assertNotNull(DownloadedLyrics.read(target))
            assertEquals(listOf("Fresh line", "Second line"), restored.lines.map { it.text })

            assertFalse(DownloadedLyrics.save(track, target) { LyricsDocument(emptyList()) })
            assertEquals(listOf("Fresh line", "Second line"),
                assertNotNull(DownloadedLyrics.read(target)).lines.map { it.text })

            assertFalse(DownloadedLyrics.save(track, target) { error("offline") })
            assertEquals(listOf("Fresh line", "Second line"),
                assertNotNull(DownloadedLyrics.read(target)).lines.map { it.text })

            target.writeText("""{"lines":[{"timeMs":1000,"text":"old file"}]}""")
            assertEquals(listOf("old file"), assertNotNull(DownloadedLyrics.read(target)).lines.map { it.text })
        } finally {
            directory.deleteRecursively()
        }
    }
}
