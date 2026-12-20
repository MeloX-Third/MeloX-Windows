package melox.platform

import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.LongByReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class WindowsSmtcProtocolTest {
    private fun playing(revision: Long = 4L, requested: Boolean = true) = SystemMediaSnapshot(
        revision = revision,
        status = if (requested) SystemMediaStatus.Playing else SystemMediaStatus.Paused,
        track = SystemMediaTrack("Fixture Track", listOf("AC/DC", "Fixture Artist"), "Never exported", 10_000L),
        canPlay = true, canPause = true, canGoNext = true, canGoPrevious = false, playRequested = requested,
    )

    @Test fun onlyAllowedTitleArtistsAndButtonCapabilitiesCrossTheBridge() {
        val frame = playing().copy(track = SystemMediaTrack("local file:///tmp/private.wav",
            listOf("AC/DC", "C:\\Music\\private.wav", "https://example.invalid/a",
                "authorization: Bearer secret", "me@example.invalid", "Fixture\r\nArtist"),
            "Private Album One", 12_000)).windowsFrame()
        assertEquals("", frame.title)
        assertEquals("AC/DC / Fixture Artist", frame.artist)
        assertEquals(WindowsSmtcPause or WindowsSmtcNext, frame.buttons)
        assertEquals(2, frame.status)
        assertNull(WindowsSmtcEvent(4,WindowsSmtcPlay).allowedBy(frame))
        assertNull(WindowsSmtcEvent(4,WindowsSmtcPrevious).allowedBy(frame))
        assertNull(WindowsSmtcEvent(4,WindowsSmtcPause or WindowsSmtcNext).allowedBy(frame))
        assertEquals(SystemMediaCommand.Pause, WindowsSmtcEvent(4,WindowsSmtcPause).allowedBy(frame))
        assertEquals(SystemMediaCommand.Next, WindowsSmtcEvent(4,WindowsSmtcNext).allowedBy(frame))
        assertEquals(WindowsSmtcFrame(0,0,0,"",""), playing().copy(track = null).windowsFrame())
        assertEquals(WindowsSmtcFrame(0,0,0,"",""), playing().copy(status = SystemMediaStatus.Stopped).windowsFrame())
    }

    @Test fun ambiguousTextOrOverlongFieldsDoNotPartiallyRevealPrivateData() {
        assertEquals("",windowsSmtcText("x".repeat(257)))
        assertEquals("",windowsSmtcText("source library/private.wav"))
        assertEquals("",windowsSmtcText("key: API-key=fixture"))
        assertEquals("",windowsSmtcText("source https://example.invalid/test"))
        assertEquals("歌 名",windowsSmtcText(" 歌\r\n\u202e名 "))
        assertEquals("AC/DC",windowsSmtcText("AC/DC"))
    }

    @Test fun explicitConsentAndOpenFailureNeverPollOrPublish() = runBlocking {
        val optOut = Fake()
        assertEquals(0,driveWindowsSmtc(optOut,{false},{error("unexpected frame")},{error("unexpected event")},{}))
        assertEquals(emptyList(),optOut.trace)
        val failed = Fake(openResult = -123)
        assertEquals(-123,driveWindowsSmtc(failed,{true},{error("unexpected frame")},{error("unexpected event")},{}))
        assertEquals(listOf("open"),failed.trace)
    }

    @Test fun onlyKnownLiveEventsDispatchAndDuplicateFramesAreNotRepublished() = runBlocking {
        var ticks = 0
        val out = mutableListOf<WindowsSmtcEvent>()
        val fake = Fake(reads = listOf(
            WindowsSmtcRead.Event(WindowsSmtcEvent(1,WindowsSmtcPlay)),
            WindowsSmtcRead.Event(WindowsSmtcEvent(4,WindowsSmtcPause)),
            WindowsSmtcRead.Event(WindowsSmtcEvent(4,WindowsSmtcNext)),
            WindowsSmtcRead.Event(WindowsSmtcEvent(4,WindowsSmtcPrevious)),
        ))
        val ret=driveWindowsSmtc(fake,{ticks<4},{playing().windowsFrame()},{out+=it},{ticks++})
        assertEquals(0,ret)
        assertEquals(listOf(WindowsSmtcEvent(4,WindowsSmtcPause),WindowsSmtcEvent(4,WindowsSmtcNext)),out)
        assertEquals(listOf("open","publish:4","poll","poll","poll","poll","close"),fake.trace)
    }

    @Test fun failureAndCancellationBothCloseOnceAndPublishNoPendingAction() = runBlocking {
        val bad = Fake(publishResult = -987)
        assertEquals(-987,driveWindowsSmtc(bad,{true},{playing().windowsFrame()},{error("unexpected event")},{}))
        assertEquals(listOf("open","publish:4","close"),bad.trace)
        val thrown = Fake()
        assertFailsWith<CancellationException> {
            driveWindowsSmtc(thrown,{true},{playing().windowsFrame()},{error("unexpected event")},
                { throw CancellationException("window closed") })
        }
        assertEquals(listOf("open","publish:4","poll","close"),thrown.trace)
    }

    @Test fun consentRevokedBetweenReadAndDispatchDoesNotTouchThePlayer() = runBlocking {
        var allowed = true
        val stale=Fake(reads = listOf(WindowsSmtcRead.Event(WindowsSmtcEvent(4,WindowsSmtcNext))),
            onRead = { allowed = false })
        assertEquals(0,driveWindowsSmtc(stale,{allowed},{playing().windowsFrame()},{error("unexpected stale event")},{}))
        assertEquals(listOf("open","publish:4","poll","close"),stale.trace)
    }

    @Test fun actualJnaAdapterUsesWideTextAndA64BitRevisionOnTheSyntheticBoundary() {
        val hwnd = Pointer.createConstant(0x1234L)
        var called: List<Any>? = null
        var polls=0
        var closed=0
        val abi=object : MeloXSmtcNativeV2 {
            override fun MeloXSmtcAbiVersion()=2
            override fun MeloXSmtcOpen(hwndFromJna: Pointer):Int {
                assertEquals(Pointer.nativeValue(hwnd),Pointer.nativeValue(hwndFromJna))
                return 0
            }
            override fun MeloXSmtcPublish(revision: Long,status: Int,buttons: Int,title: WString,titleLength: Int,artist: WString,artistLength: Int):Int {
                called=listOf(revision,status,buttons,title.toString(),titleLength,artist.toString(),artistLength)
                return 0
            }
            override fun MeloXSmtcPoll(revision: LongByReference):Int {
                revision.value=5_000_000_000L
                return if (polls++ == 0) WindowsSmtcPrevious else -42
            }
            override fun MeloXSmtcClose():Int { closed++; return 0 }
        }
        val realAdapter = NativeWindowsSmtcBackend(abi,hwnd)
        assertEquals(0,realAdapter.open())
        val title="Offline 🎵"
        val artist="峰"
        assertEquals(0,realAdapter.publish(WindowsSmtcFrame(5_000_000_000L,1,WindowsSmtcPrevious,title,artist)))
        assertEquals(listOf<Any>(5_000_000_000L,1,WindowsSmtcPrevious,title,title.length,artist,artist.length),called)
        assertEquals(WindowsSmtcRead.Event(WindowsSmtcEvent(5_000_000_000L,WindowsSmtcPrevious)),realAdapter.read())
        assertEquals(WindowsSmtcRead.Failed(-42),realAdapter.read())
        assertEquals(0,realAdapter.close())
        assertEquals(1,closed)
    }

    private class Fake(
        private val openResult: Int=0, private val publishResult: Int=0,
        reads: List<WindowsSmtcRead> = emptyList(), private val onRead: ()->Unit = {},
    ): WindowsSmtcBackend {
        val trace= mutableListOf<String>()
        private val answers=ArrayDeque(reads)
        override fun open():Int { trace+="open"; return openResult }
        override fun publish(frame: WindowsSmtcFrame):Int { trace+="publish:"+frame.revision; return publishResult }
        override fun read():WindowsSmtcRead { trace+="poll"; onRead(); return answers.removeFirstOrNull() ?: WindowsSmtcRead.Empty }
        override fun close():Int { trace+="close"; return 0 }
    }
}
