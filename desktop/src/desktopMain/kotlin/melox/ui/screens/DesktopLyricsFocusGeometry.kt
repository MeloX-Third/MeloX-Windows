package melox.ui.screens

import kotlin.math.max

/** Resolves the desktop standard LyricsX top anchor against the measured row. */
internal object DesktopLyricsFocusGeometry {
    fun topOffset(viewportHeight: Float, rowHeight: Float, requestedTop: Float): Float {
        val available = max(viewportHeight - rowHeight, 0f)
        return requestedTop.coerceIn(0f, available)
    }
}
