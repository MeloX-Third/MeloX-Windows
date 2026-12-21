package melox.platform

internal const val WindowsSmtcPlay = 1
internal const val WindowsSmtcPause = 2
internal const val WindowsSmtcNext = 4
internal const val WindowsSmtcPrevious = 8
internal const val WindowsSmtcSeekPosition = 16
internal const val WindowsSmtcMaxTimelineUs = Long.MAX_VALUE / 10L
private const val TimelinePeriodMs = 5_000L
private const val PositionJumpUs = 1_500_000L
internal const val WindowsSmtcMaxText = 256

/** The only playing data allowed out to Windows. Revision is an in-process event fence. */
internal data class WindowsSmtcFrame(
    val revision: Long, val status: Int, val buttons: Int, val title: String, val artist: String,
    val seekDurationUs: Long = 0L, val positionUs: Long = 0L,
    // This in-process token is never passed to WinRT or the native API.
    val commandTrackId: String? = null,
) {
    fun presentation(): WindowsSmtcFrame = copy(positionUs = 0L)
}

private val smtcWhitespace = Regex("""[\p{Cc}\p{Z}\s]+""")
private val smtcFormatting = Regex("[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]")
private val smtcPrivateText = Regex(
    """(?:^|[\s"'(=\[])(?:[/\\]\S|~[/\\]|[a-z]:[/\\]|\.{1,2}[/\\]|(?:file|content|smb|mailto|data):)|""" +
        """[a-z][a-z0-9+.-]{1,16}:[/\\]{1,2}|\bwww\.|\b\S+@\S+\.[a-z]+\b|""" +
        """\b(?:access[_ -]?token|api[_ -]?key|password|authorization|cookie)\s*[:=]|\bbearer\s+\S|""" +
        """\b[^\s/\\]+[/\\][^\s]+\.(?:mp3|m4a|wav|aif|aiff|flac|ape|ogg|opus|aac|wma)\b""",
    RegexOption.IGNORE_CASE,
)

internal fun windowsSmtcText(raw: String): String {
    if (raw.length > WindowsSmtcMaxText) return ""
    val value = raw.replace(smtcFormatting, "").replace(smtcWhitespace, " ").trim()
    return value.takeUnless(smtcPrivateText::containsMatchIn).orEmpty()
}

internal fun SystemMediaSnapshot.windowsFrame(): WindowsSmtcFrame {
    val current = track
    if (current == null || revision <= 0 || status == SystemMediaStatus.Stopped) return WindowsSmtcFrame(0, 0, 0, "", "")
    var mask = 0
    if (canPlay && !playRequested) mask = mask or WindowsSmtcPlay
    if (canPause && playRequested) mask = mask or WindowsSmtcPause
    if (canGoNext) mask = mask or WindowsSmtcNext
    if (canGoPrevious) mask = mask or WindowsSmtcPrevious
    val seekEnd = current.durationUs.takeIf { canSeek && trackId != null && it in 1L..WindowsSmtcMaxTimelineUs } ?: 0L
    if (seekEnd > 0L) mask = mask or WindowsSmtcSeekPosition
    val artists = current.artists.asSequence().take(6).map(::windowsSmtcText)
        .filter(String::isNotBlank).distinct().joinToString(" / ").takeIf { it.length <= WindowsSmtcMaxText }.orEmpty()
    return WindowsSmtcFrame(revision, if (status == SystemMediaStatus.Playing) 2 else 1,
        mask, windowsSmtcText(current.title), artists, seekEnd, positionUs.coerceIn(0L, seekEnd), trackId.takeIf { seekEnd > 0L })
}

internal data class WindowsSmtcEvent(val revision: Long, val button: Int, val positionUs: Long? = null) {
    fun allowedBy(current: WindowsSmtcFrame): SystemMediaCommand? {
        if (revision <= 0 || current.revision != revision || current.buttons and button == 0) return null
        if (button != WindowsSmtcSeekPosition && positionUs != null) return null
        return when (button) {
            WindowsSmtcSeekPosition -> {
                val key = current.commandTrackId ?: return null
                val position = positionUs ?: return null
                if (current.seekDurationUs <= 0L || position !in 0L..current.seekDurationUs) return null
                SystemMediaCommand.SetPosition(key, position)
            }
            WindowsSmtcPlay -> SystemMediaCommand.Play
            WindowsSmtcPause -> SystemMediaCommand.Pause
            WindowsSmtcNext -> SystemMediaCommand.Next
            WindowsSmtcPrevious -> SystemMediaCommand.Previous
            else -> null
        }
    }
}

internal data class WindowsSmtcConsent(
    val allowed: Boolean = false,
    val generation: Long = 0L,
    val grantedContext: WindowsSmtcContextEpoch? = null,
)
internal data class WindowsSmtcContextEpoch(
    val selection: Long, val login: Long, val netease: Long, val jellyfin: Long, val spotify: Long, val youtube: Long,
)
internal data class WindowsSmtcTicket(val consent: WindowsSmtcConsent, val epoch: WindowsSmtcContextEpoch) {
    fun permits(now: WindowsSmtcConsent, currentEpoch: WindowsSmtcContextEpoch, visible: Boolean): Boolean =
        visible && consent.allowed && now == consent && currentEpoch == epoch
}

internal sealed interface WindowsSmtcRead {
    data object Empty : WindowsSmtcRead
    data class Event(val value: WindowsSmtcEvent) : WindowsSmtcRead
    data class Failed(val hresult: Int) : WindowsSmtcRead
}

internal interface WindowsSmtcBackend {
    fun open(): Int
    fun publish(frame: WindowsSmtcFrame): Int
    fun publishTimeline(revision: Long, durationUs: Long, positionUs: Long): Int
    fun read(): WindowsSmtcRead
    fun close(): Int
}

/** Run on one native owner thread. Only small scalar messages traverse the boundary. */
internal suspend fun driveWindowsSmtc(
    backend: WindowsSmtcBackend,
    eligible: suspend () -> Boolean,
    snapshot: suspend () -> WindowsSmtcFrame?,
    dispatch: suspend (WindowsSmtcEvent) -> Unit,
    pause: suspend () -> Unit,
    onOpened: () -> Unit = {},
    monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
): Int {
    if (!eligible()) return 0
    val opened = backend.open()
    if (opened < 0) return opened
    try {
        onOpened()
        var lastDisplay: WindowsSmtcFrame? = null
        var lastTimeline: Long? = null
        var lastSentAtMs: Long? = null
        var lastPositionSample: Long? = null
        while (eligible()) {
            val state = snapshot() ?: break
            val display = state.presentation()
            if (display != lastDisplay) {
                val submission = backend.publish(state)
                if (submission < 0) return submission
                lastDisplay = display
                lastTimeline = state.positionUs.takeIf { state.seekDurationUs > 0L }
                lastSentAtMs = monotonicMs().takeIf { state.seekDurationUs > 0L }
                lastPositionSample = null
            }
            if (state.seekDurationUs > 0L) {
                val now = monotonicMs()
                val prior = lastPositionSample
                val since = lastSentAtMs
                val jumped = prior != null && kotlin.math.abs(state.positionUs - prior) >= PositionJumpUs
                val elapsed = since != null && now - since >= TimelinePeriodMs
                if (since == null || jumped || (state.status == 2 && elapsed) ||
                    (state.status == 1 && state.positionUs != lastTimeline)) {
                    val submission = backend.publishTimeline(state.revision, state.seekDurationUs, state.positionUs)
                    if (submission < 0) return submission
                    lastTimeline = state.positionUs
                    lastSentAtMs = now
                }
                lastPositionSample = state.positionUs
            } else {
                lastPositionSample = null
                lastSentAtMs = null
                lastTimeline = null
            }
            when (val event = backend.read()) {
                WindowsSmtcRead.Empty -> Unit
                is WindowsSmtcRead.Failed -> return event.hresult
                is WindowsSmtcRead.Event -> {
                    if (event.value.allowedBy(state) != null && eligible()) {
                        dispatch(event.value)
                        if (event.value.button == WindowsSmtcSeekPosition) lastSentAtMs = null
                    }
                }
            }
            pause()
        }
        return 0
    } finally {
        backend.close()
    }
}
