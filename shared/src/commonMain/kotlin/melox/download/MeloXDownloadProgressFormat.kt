package melox.download

import java.util.Locale

/** Android 6d1f1847 download progress formatting, kept independent of Compose and platform locale UI. */
fun computeDownloadFraction(receivedByteCount: Long, expectedByteCount: Long?): Float? {
    val expected = expectedByteCount?.takeIf { it > 0L } ?: return null
    return (receivedByteCount.toDouble() / expected.toDouble()).coerceIn(0.0, 1.0).toFloat()
}

fun formatDownloadByteCount(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe >= 1_048_576L -> String.format(Locale.ROOT, "%.1f MB", safe / 1_048_576f)
        safe >= 1_024L -> String.format(Locale.ROOT, "%.0f KB", safe / 1_024f)
        else -> "$safe B"
    }
}

fun formatDownloadBytesPerSecond(bytesPerSecond: Long): String {
    val safe = bytesPerSecond.coerceAtLeast(0L)
    return when {
        safe >= 1_048_576L -> String.format(Locale.ROOT, "%.1f MB/s", safe / 1_048_576f)
        safe >= 1_024L -> String.format(Locale.ROOT, "%.0f KB/s", safe / 1_024f)
        safe > 0L -> "$safe B/s"
        else -> "0 KB/s"
    }
}

fun formatDownloadProgressDetail(
    receivedByteCount: Long,
    expectedByteCount: Long?,
    bytesPerSecond: Long,
    preparingLabel: String,
): String {
    val parts = buildList {
        if (bytesPerSecond > 0L) add(formatDownloadBytesPerSecond(bytesPerSecond))
        when {
            expectedByteCount != null && expectedByteCount > 0L ->
                add("${formatDownloadByteCount(receivedByteCount)} / ${formatDownloadByteCount(expectedByteCount)}")
            receivedByteCount > 0L ->
                add(formatDownloadByteCount(receivedByteCount))
            else ->
                add(preparingLabel)
        }
    }
    return parts.joinToString(" · ")
}
