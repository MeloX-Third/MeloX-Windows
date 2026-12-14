package melox.provider.local

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import melox.lyrics.LyricAgentAlignment
import melox.lyrics.LyricSource
import melox.lyrics.TtmlLyricsParser
import melox.platform.getPreferences

class LocalMusicLyricsPersistenceTest {
    @Test
    fun cachedTtmlBackgroundVocalsSurviveRepositoryReload() {
        val preferences = getPreferences("local-music-lyrics-persistence-test").also { it.clear() }
        try {
            val repository = LocalMusicRepository(preferences)
            repository.replaceTracks(listOf(LocalTrackRecord(
                fileKey = "fixture-key", contentUri = "file:///fixture.wav", displayName = "fixture.wav",
                title = "fixture", artist = "artist", album = "album", durationMs = 4_000,
                mimeType = "audio/wav", sizeBytes = 10, lastModifiedMs = 1,
            )))
            val lyrics = TtmlLyricsParser.parse("""
                <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
                  <head><metadata><ttm:agent xml:id="v1"/><ttm:agent xml:id="v2"/></metadata></head>
                  <body><div><p begin="00:00:01.000" end="00:00:04.000" ttm:agent="v2">
                    <span begin="00:00:01.000" end="00:00:02.000">主唱</span>
                    <span ttm:role="x-bg" begin="00:00:01.500" end="00:00:03.000">
                      <span begin="00:00:01.500" end="00:00:02.250">和</span><span begin="00:00:02.250" end="00:00:03.000">声</span>
                    </span>
                  </p></div></body>
                </tt>
            """.trimIndent()).copy(source = LyricSource.Local)

            assertEquals(2, lyrics.lines.single().accompaniment.single().syllables.size)
            assertTrue(repository.updateLyrics("fixture-key", lyrics))

            val restored = assertNotNull(LocalMusicRepository(preferences).track("fixture-key")?.cachedLyrics)
            val background = restored.lines.single().accompaniment.single()
            assertEquals("和声", background.text)
            assertEquals(listOf(1_500L, 2_250L), background.syllables.map { it.startTimeMs })
            assertEquals(LyricAgentAlignment.Flipped, background.agent?.alignment)
        } finally {
            preferences.clear()
        }
    }
}
