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
}
