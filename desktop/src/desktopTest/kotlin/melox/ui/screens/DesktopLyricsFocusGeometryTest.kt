package melox.ui.screens

import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopLyricsFocusGeometryTest {
    @Test
    fun measuredRowUsesTheRecoveredStandardLyricsTopAnchor() {
        assertEquals(69.734375f, DesktopLyricsFocusGeometry.topOffset(800f, 32f, 69.734375f))
    }

    @Test
    fun topAnchorClampsWhenTheFocusedRowCannotFitBelowIt() {
        assertEquals(50f, DesktopLyricsFocusGeometry.topOffset(80f, 30f, 69.734375f))
        assertEquals(0f, DesktopLyricsFocusGeometry.topOffset(80f, 100f, 69.734375f))
    }
}
