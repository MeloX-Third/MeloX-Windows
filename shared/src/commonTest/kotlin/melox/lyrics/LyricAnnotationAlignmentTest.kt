package melox.lyrics

import kotlin.test.*

class LyricAnnotationAlignmentTest {
    @Test fun unmatchedHeaderDoesNotShiftEveryTranslation() {
        val primary = listOf(
            LyricLine(0, text = "credit header"),
            LyricLine(10_000, text = "first verse"),
            LyricLine(20_000, text = "untranslated verse"),
            LyricLine(30_000, text = "last verse"),
        )
        val annotations = listOf(LyricLine(10_000, text = "first translation"), LyricLine(30_000, text = "last translation"))
        val result = NeteaseLyricParser.alignSecondary(primary, annotations)
        assertNull(result[0])
        assertEquals("first translation", result[1]?.text)
        assertNull(result[2])
        assertEquals("last translation", result[3]?.text)
    }

    @Test fun lrclibInstrumentalLinesRemainUntimedByGraphemeProcessor() {
        val result = LrcLibLyricsClient().parseLrc("[00:01.50]voice\n[00:03.000]\n[00:07.25]next voice")
        assertEquals(listOf(1_500L, 3_000L, 7_250L), result.lines.map { it.timeMs })
        assertEquals("", result.lines[1].text)
        assertFalse(result.pseudoTimingAllowed)
    }

    @Test fun lrcFormattedAnnotationsCanUseTheWordTimeline() {
        val result = NeteaseLyricParser.parse(
            yrc = "[11850,3240](11850,3240,0)君を見てると\n[35090,2770](35090,2770,0)二人の距離",
            lrc = "[00:05.44]君を見てると\n[00:33.38]二人の距離",
            translatedYrc = "[00:11.850]每当看到你",
            translatedLrc = "[00:05.44]备用译文\n[00:33.38]两个人的距离",
            romanizedYrc = "[00:11.850]kimi o miteru to",
        )
        assertEquals(listOf(11_850L, 35_090L), result.lines.map { it.timeMs })
        assertEquals(listOf("每当看到你", "两个人的距离"), result.lines.map { it.translation })
        assertEquals("kimi o miteru to", result.lines.first().romanization)
    }
}
