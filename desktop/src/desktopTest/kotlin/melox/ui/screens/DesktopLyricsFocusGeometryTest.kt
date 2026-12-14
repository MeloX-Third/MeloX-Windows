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

    @Test
    fun sourceGlyphLiftScalesToTheSelectedMotionProfile() {
        assertEquals(3f, DesktopLyricsFocusGeometry.profileGlyphLift(3.4f, 3.4f, 3f), .0001f)
        assertEquals(2f, DesktopLyricsFocusGeometry.profileGlyphLift(3.4f, 3.4f, 2f), .0001f)
        assertEquals(3.4f, DesktopLyricsFocusGeometry.profileGlyphLift(3.4f, 0f, 3f), .0001f)
    }

    @Test
    fun sourceLineScaleInterpolatesBetweenDeselectedAndSelectedSizes() {
        assertEquals(.98f, DesktopLyricsFocusGeometry.profileLineScale(0f, .98f), .0001f)
        assertEquals(.99f, DesktopLyricsFocusGeometry.profileLineScale(.5f, .98f), .0001f)
        assertEquals(1f, DesktopLyricsFocusGeometry.profileLineScale(1f, .98f), .0001f)
    }

    @Test
    fun sourceAnnotationSizesFollowStandardAndPrettyProfiles() {
        assertEquals(13f, DesktopLyricsFocusGeometry.profileAnnotationFontSize(24f, .46f))
        assertEquals(33.12f, DesktopLyricsFocusGeometry.profileAnnotationFontSize(72f, .46f), .001f)
        assertEquals(41.04f, DesktopLyricsFocusGeometry.profileAnnotationFontSize(72f, .57f), .001f)
    }

    @Test
    fun sourceFocusOpacityAndUpcomingOpacityFollowTheProfileEndpoints() {
        assertEquals(.4f, DesktopLyricsFocusGeometry.profileFocusOpacity(0f, .4f), .0001f)
        assertEquals(1f, DesktopLyricsFocusGeometry.profileFocusOpacity(1f, .4f), .0001f)
        assertEquals(1f, DesktopLyricsFocusGeometry.profileUpcomingOpacity(0f, .4f, .5f), .0001f)
        assertEquals(.5f, DesktopLyricsFocusGeometry.profileUpcomingOpacity(1f, .4f, .5f), .0001f)
    }
}
