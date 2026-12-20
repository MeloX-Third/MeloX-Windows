package melox.platform

internal const val WindowsSmtcPlay = 1
internal const val WindowsSmtcPause = 2
internal const val WindowsSmtcNext = 4
internal const val WindowsSmtcPrevious = 8
internal const val WindowsSmtcMaxText = 256

/** The only playing data allowed out to Windows. Revision is an in-process event fence. */
internal data class WindowsSmtcFrame(val revision: Long, val status: Int, val buttons: Int, val title: String, val artist: String)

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
    val artists = current.artists.asSequence().take(6).map(::windowsSmtcText)
        .filter(String::isNotBlank).distinct().joinToString(" / ").takeIf { it.length <= WindowsSmtcMaxText }.orEmpty()
    return WindowsSmtcFrame(revision, if (status == SystemMediaStatus.Playing) 2 else 1,
        mask, windowsSmtcText(current.title), artists)
}

internal data class WindowsSmtcEvent(val revision: Long, val button: Int) {
    fun allowedBy(current: WindowsSmtcFrame): SystemMediaCommand? {
        if (revision <= 0 || current.revision != revision || current.buttons and button == 0) return null
        return when (button) {
            WindowsSmtcPlay -> SystemMediaCommand.Play
            WindowsSmtcPause -> SystemMediaCommand.Pause
            WindowsSmtcNext -> SystemMediaCommand.Next
            WindowsSmtcPrevious -> SystemMediaCommand.Previous
            else -> null
        }
    }
}

internal sealed interface WindowsSmtcRead {
    data object Empty : WindowsSmtcRead
    data class Event(val value: WindowsSmtcEvent) : WindowsSmtcRead
    data class Failed(val hresult: Int) : WindowsSmtcRead
}

internal interface WindowsSmtcBackend {
    fun open(): Int
    fun publish(frame: WindowsSmtcFrame): Int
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
): Int {
    if (!eligible()) return 0
    val opened = backend.open()
    if (opened < 0) return opened
    try {
        onOpened()
        var last: WindowsSmtcFrame? = null
        while (eligible()) {
            val state = snapshot() ?: break
            if (state != last) {
                val submission = backend.publish(state)
                if (submission < 0) return submission
                last = state
            }
            when (val event = backend.read()) {
                WindowsSmtcRead.Empty -> Unit
                is WindowsSmtcRead.Failed -> return event.hresult
                is WindowsSmtcRead.Event -> {
                    if (event.value.allowedBy(state) != null && eligible()) dispatch(event.value)
                }
            }
            pause()
        }
        return 0
    } finally {
        backend.close()
    }
}
