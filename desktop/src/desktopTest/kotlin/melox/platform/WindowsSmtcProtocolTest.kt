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
        val abi=object : MeloXSmtcNativeV3 {
            override fun MeloXSmtcAbiVersion()=3
            override fun MeloXSmtcOpen(hwndFromJna: Pointer):Int {
                assertEquals(Pointer.nativeValue(hwnd),Pointer.nativeValue(hwndFromJna))
                return 0
            }
            override fun MeloXSmtcPublish(revision: Long,status: Int,buttons: Int,seekDurationUs: Long,positionUs: Long,title: WString,titleLength: Int,artist: WString,artistLength: Int):Int {
                called=listOf(revision,status,buttons,seekDurationUs,positionUs,title.toString(),titleLength,artist.toString(),artistLength)
                return 0
            }
            override fun MeloXSmtcSetTimeline(revision: Long, durationUs: Long, positionUs: Long): Int {
                assertEquals(5_000_000_000L, revision)
                assertEquals(6_000_000_000L, durationUs)
                assertEquals(4_300_000_900L, positionUs)
                return 0
            }
            override fun MeloXSmtcPoll(revision: LongByReference, positionUs: LongByReference):Int {
                revision.value=5_000_000_000L
                positionUs.value=4_300_000_900L
                return if (polls++ == 0) WindowsSmtcSeekPosition else -42
            }
            override fun MeloXSmtcClose():Int { closed++; return 0 }
        }
        val realAdapter = NativeWindowsSmtcBackend(abi,hwnd)
        assertEquals(0,realAdapter.open())
        val title="Offline 🎵"
        val artist="峰"
        val mask = WindowsSmtcPrevious or WindowsSmtcSeekPosition
        assertEquals(0,realAdapter.publish(WindowsSmtcFrame(5_000_000_000L,1,mask,title,artist,6_000_000_000L,4_100_000_200L)))
        assertEquals(listOf<Any>(5_000_000_000L,1,mask,6_000_000_000L,4_100_000_200L,title,title.length,artist,artist.length),called)
        assertEquals(0, realAdapter.publishTimeline(5_000_000_000L,6_000_000_000L,4_300_000_900L))
        assertEquals(WindowsSmtcRead.Event(WindowsSmtcEvent(5_000_000_000L,WindowsSmtcSeekPosition,4_300_000_900L)),realAdapter.read())
        assertEquals(WindowsSmtcRead.Failed(-42),realAdapter.read())
        assertEquals(0,realAdapter.close())
        assertEquals(1,closed)
    }

    private fun timeline(revision: Long = 4, position: Long = 0, running: Boolean = true) =
        playing(revision, running).copy(
            track = SystemMediaTrack("Fixture Track", listOf("AC/DC"), "not exported", 12_000_000L),
            positionUs = position, canSeek = true,
        ).windowsFrame()

    @Test fun timelineSeekRequiresSameOccurrenceAndValidAbsoluteBounds() {
        val frame = timeline(position = 20_000_000)
        assertEquals(12_000_000L, frame.seekDurationUs)
        assertEquals(12_000_000L, frame.positionUs)
        val request = WindowsSmtcEvent(4, WindowsSmtcSeekPosition, 3_250_000)
        assertEquals(SystemMediaCommand.SetPosition("/org/mpris/MediaPlayer2/Track/t4",3_250_000), request.allowedBy(frame))
        assertNull(request.allowedBy(timeline(revision = 5)))
        assertNull(request.allowedBy(playing().windowsFrame()))
        assertEquals(SystemMediaCommand.SetPosition("/org/mpris/MediaPlayer2/Track/t4",0L), request.copy(positionUs = 0L).allowedBy(frame))
        assertEquals(SystemMediaCommand.SetPosition("/org/mpris/MediaPlayer2/Track/t4",12_000_000L), request.copy(positionUs = 12_000_000L).allowedBy(frame))
        for (invalid in listOf(-1L, frame.seekDurationUs + 1, Long.MAX_VALUE)) {
            assertNull(request.copy(positionUs = invalid).allowedBy(frame))
        }
        assertNull(request.copy(positionUs = null).allowedBy(frame))
        assertNull(request.copy(button = WindowsSmtcNext).allowedBy(frame))
        val big = playing().copy(canSeek = true, track = SystemMediaTrack("Fixture",emptyList(),"",Long.MAX_VALUE)).windowsFrame()
        assertEquals(0L, big.seekDurationUs)
        assertEquals(0, big.buttons and WindowsSmtcSeekPosition)
    }

    @Test fun timelineRefreshDoesNotRotateMetadataLeaseOrReplayAStaleSeek() = runBlocking {
        val frames = listOf(timeline(position=1_000_000), timeline(position=1_120_000), timeline(position=1_200_000),
            timeline(position=1_240_000), timeline(position=1_300_000), timeline(position=8_300_000),
            timeline(position=8_300_000,running=false))
        val millis = listOf(0L,100L,5_050L,5_220L,5_400L,5_540L,5_700L)
        val request = WindowsSmtcEvent(4,WindowsSmtcSeekPosition,8_300_000)
        val events=mutableListOf<WindowsSmtcEvent>()
        val fake=Fake(reads=listOf(WindowsSmtcRead.Empty,WindowsSmtcRead.Event(request.copy(revision=3)),
            WindowsSmtcRead.Empty,WindowsSmtcRead.Event(request)))
        var i=0
        assertEquals(0, driveWindowsSmtc(fake,{i<frames.size},{frames[i]},{events+=it},{i++},monotonicMs={millis[i]}))
        assertEquals(listOf(request),events)
        assertEquals(listOf(frames.first(),frames.last()), fake.frames)
        assertEquals(listOf("timeline:4:12000000:1200000","timeline:4:12000000:1300000","timeline:4:12000000:8300000"),
            fake.trace.filter { it.startsWith("timeline:") })
    }

    @Test fun repeatedTrackWaitsForItsOwnClockAndRejectsThePriorRequest() {
        val model = SystemMediaModel()
        val first = SystemMediaInput(occurrence = "first", title = "Same title", playing = true,
            playRequested = true, hasMedia = true, durationMs = 15_000, positionMs = 10_000)
        val ready = model.snapshot(first)
        val remote = WindowsSmtcEvent(ready.revision, WindowsSmtcSeekPosition, 3_000_000)
        assertEquals(SystemMediaAction.Seek(3_000), ready.actionFor(ready.revision, assertNotNull(remote.allowedBy(ready.windowsFrame()))))
        val pending = model.snapshot(first.copy(occurrence = "second", hasMedia = false))
        assertEquals(WindowsSmtcFrame(0,0,0,"",""), pending.windowsFrame())
        assertNull(remote.allowedBy(pending.windowsFrame()))
        val resumed = model.snapshot(first.copy(occurrence = "second", positionMs = 0))
        assertEquals(0L, resumed.windowsFrame().positionUs)
        assertNull(remote.allowedBy(resumed.windowsFrame()))
    }

    @Test fun failedTimelineCannotPollOrDispatchTheNextRound() = runBlocking {
        var tick=0
        val fake=Fake(timelineResult=-102)
        assertEquals(-102,driveWindowsSmtc(fake,{tick<3},{timeline(position=tick*2_500_000L)},{error("no dispatch")},{tick++},monotonicMs={0}))
        assertEquals(listOf("open","publish:4","poll","timeline:4:12000000:2500000","close"),fake.trace)
    }

    @Test fun accountSourceAndAConsentBounceCannotReviveAnOldTicket() {
        val context=WindowsSmtcContextEpoch(1,1,1,1,1,1)
        val allow=WindowsSmtcConsent(true,7,context)
        val token=WindowsSmtcTicket(allow,context)
        assertTrue(token.permits(allow,context,true))
        assertFalse(token.permits(allow,context,false))
        assertFalse(token.permits(allow.copy(allowed=false,generation=8),context,true))
        assertFalse(token.permits(allow.copy(generation=9),context,true))
        assertFalse(token.permits(allow,context.copy(selection=2),true))
        assertFalse(token.permits(allow,context.copy(login=2),true))
        assertFalse(token.permits(allow,context.copy(spotify=2),true))
    }

    private class Fake(
        private val openResult: Int=0, private val publishResult: Int=0,
        reads: List<WindowsSmtcRead> = emptyList(), private val onRead: ()->Unit = {},
        private val timelineResult: Int=0,
    ): WindowsSmtcBackend {
        val trace= mutableListOf<String>()
        val frames=mutableListOf<WindowsSmtcFrame>()
        private val answers=ArrayDeque(reads)
        override fun open():Int { trace+="open"; return openResult }
        override fun publish(frame: WindowsSmtcFrame):Int { frames+=frame; trace+="publish:"+frame.revision; return publishResult }
        override fun publishTimeline(revision: Long,durationUs: Long,positionUs: Long):Int {
            trace+="timeline:$revision:$durationUs:$positionUs"
            return timelineResult
        }
        override fun read():WindowsSmtcRead { trace+="poll"; onRead(); return answers.removeFirstOrNull() ?: WindowsSmtcRead.Empty }
        override fun close():Int { trace+="close"; return 0 }
    }
}
