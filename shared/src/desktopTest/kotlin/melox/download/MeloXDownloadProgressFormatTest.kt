package melox.download

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MeloXDownloadProgressFormatTest {
    @Test fun fractionNeedsAPositiveExpectedSize() {
        assertNull(computeDownloadFraction(100, null))
        assertNull(computeDownloadFraction(100, 0))
        assertEquals(0.5f, computeDownloadFraction(512, 1_024))
        assertEquals(1f, computeDownloadFraction(2_048, 1_024))
    }

    @Test fun byteCountUsesBinaryUnits() {
        assertEquals("999 B", formatDownloadByteCount(999))
        assertEquals("1 KB", formatDownloadByteCount(1_024))
        assertEquals("1.5 MB", formatDownloadByteCount(1_572_864))
        assertEquals("0 B", formatDownloadByteCount(-1))
    }

    @Test fun speedUsesBinaryUnitsAndZeroFallback() {
        assertEquals("0 KB/s", formatDownloadBytesPerSecond(0))
        assertEquals("512 B/s", formatDownloadBytesPerSecond(512))
        assertEquals("2 KB/s", formatDownloadBytesPerSecond(2_048))
        assertEquals("1.5 MB/s", formatDownloadBytesPerSecond(1_572_864))
    }

    @Test fun detailKeepsPreparingUntilBytesOrExpectedExist() {
        assertEquals("preparing", formatDownloadProgressDetail(0, null, 0, "preparing"))
        assertEquals("0 B / 1 KB", formatDownloadProgressDetail(0, 1_024, 0, "preparing"))
        assertEquals("1.0 MB/s · 1 KB / 2 KB",
            formatDownloadProgressDetail(1_024, 2_048, 1_048_576, "preparing"))
        assertEquals("2 KB", formatDownloadProgressDetail(2_048, null, 0, "preparing"))
    }
}
