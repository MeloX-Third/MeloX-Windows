package melox.ui.screens

import kotlin.math.max

/** Resolves the desktop standard LyricsX top anchor against the measured row. */
internal object DesktopLyricsFocusGeometry {
    fun topOffset(viewportHeight: Float, rowHeight: Float, requestedTop: Float): Float {
        val available = max(viewportHeight - rowHeight, 0f)
        return requestedTop.coerceIn(0f, available)
    }

    fun profileGlyphLift(currentPx: Float, defaultAmplitudePx: Float, profileAmplitudePx: Float): Float =
        if (defaultAmplitudePx > 0f) currentPx * profileAmplitudePx / defaultAmplitudePx else currentPx

    fun profileLineScale(focus: Float, deselectedScale: Float): Float {
        val progress = focus.coerceIn(0f, 1f)
        return deselectedScale + (1f - deselectedScale) * progress
    }

    fun profileAnnotationFontSize(primaryFontSize: Float, coefficient: Float, minimum: Float = 13f): Float =
        max(primaryFontSize * coefficient, minimum)

    fun profileFocusOpacity(focus: Float, deselectedOpacity: Float): Float =
        deselectedOpacity + (1f - deselectedOpacity) * focus.coerceIn(0f, 1f)

    fun profileUpcomingOpacity(focus: Float, deselectedOpacity: Float, selectedOpacity: Float): Float {
        val progress = focus.coerceIn(0f, 1f)
        val outer = profileFocusOpacity(progress, deselectedOpacity)
        val upcoming = deselectedOpacity + (selectedOpacity - deselectedOpacity) * progress
        return if (outer > 0f) (upcoming / outer).coerceIn(0f, 1f) else 0f
    }
}
