package melox.platform

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.LongByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.Window
import java.net.JarURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal interface MeloXSmtcNativeV3 : StdCallLibrary {
    fun MeloXSmtcAbiVersion(): Int
    fun MeloXSmtcOpen(hwnd: Pointer): Int
    fun MeloXSmtcPublish(revision: Long, status: Int, buttons: Int, seekDurationUs: Long, positionUs: Long,
        title: WString, titleLength: Int, artist: WString, artistLength: Int): Int
    fun MeloXSmtcSetTimeline(revision: Long, durationUs: Long, positionUs: Long): Int
    fun MeloXSmtcPoll(revision: LongByReference, positionUs: LongByReference): Int
    fun MeloXSmtcClose(): Int
}

internal object MeloXWindowsMediaSession {
    private const val Resource = "/desktop-native/windows-x64/melox_smtc.dll"
    private val mutex = Mutex()

    internal enum class State { Off, Connected, Unavailable }

    // This experimental permission is deliberately session-only and is never restored
    // from another profile or an earlier app instance.
    private val wanted = MutableStateFlow(WindowsSmtcConsent())
    val consent = wanted.asStateFlow()
    private val current = MutableStateFlow(State.Off)
    val state = current.asStateFlow()

    /** Not searched on PATH, working directory, home, load flags or Gradle development classpath.
     * The explicitly built QA payload has to live in the very same app JAR as this class. */
    private val packaged: URL? by lazy {
        if (!System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true) ||
            System.getProperty("os.arch", "") !in setOf("amd64", "x86_64")) return@lazy null
        runCatching {
            val cls = MeloXWindowsMediaSession::class.java
            val resource = cls.getResource(Resource) ?: return@runCatching null
            val jar = resource.openConnection() as? JarURLConnection ?: return@runCatching null
            if (jar.jarFileURL.toURI().normalize() != cls.protectionDomain.codeSource.location.toURI().normalize()) null
            else resource
        }.getOrNull()
    }
    val packagedSupported get() = packaged != null

    fun setEnabled(value: Boolean) {
        if (value && !packagedSupported) return
        val epoch = if (value) contextEpoch() else null
        wanted.update { if (it.allowed == value) it else WindowsSmtcConsent(value, it.generation + 1L, epoch) }
        if (!value) current.value = State.Off
    }

    private val loaded by lazy {
        val resource = packaged ?: return@lazy null
        runCatching {
            // Return only the validated application resource for this exact lookup.
            // JNA manages the locked Windows DLL's temporary extraction lifetime.
            val pinnedLoader = object : ClassLoader(null) {
                override fun getResource(name: String): URL? =
                    resource.takeIf { name == Resource.removePrefix("/") }
            }
            val dll = Native.extractFromResourcePath(Resource, pinnedLoader)
            Native.load(dll.absolutePath, MeloXSmtcNativeV3::class.java).takeIf { it.MeloXSmtcAbiVersion() == 3 }
        }.getOrNull()
    }

    private fun contextEpoch() = WindowsSmtcContextEpoch(
        melox.music.provider.MusicProviderSelectionStore.revision.value,
        melox.music.provider.ProviderAccountManager.sessionRevision.value,
        melox.account.NeteaseSessionStore.revision.value,
        melox.provider.jellyfin.JellyfinSessionStore.revision.value,
        melox.provider.spotify.SpotifySessionStore.revision.value,
        melox.provider.youtubemusic.YouTubeSessionStore.revision.value,
    )

    suspend fun bind(owner: Window, permission: WindowsSmtcConsent, visible: () -> Boolean) = mutex.withLock {
        val ticket = WindowsSmtcTicket(permission, permission.grantedContext ?: return@withLock)
        fun allowedContext() = ticket.permits(wanted.value, contextEpoch(), visible())
        fun eligibleNow() = allowedContext() && owner.isDisplayable
        fun revokeChangedContext() {
            if (ticket.epoch != contextEpoch() && wanted.compareAndSet(permission, WindowsSmtcConsent(false, permission.generation + 1L))) {
                current.value = State.Off
            }
        }
        revokeChangedContext()
        if (!allowedContext()) return@withLock
        if (!packagedSupported) { current.value = State.Unavailable; return@withLock }
        while (currentCoroutineContext().isActive && allowedContext() && !owner.isDisplayable) delay(80)
        revokeChangedContext()
        if (!eligibleNow()) return@withLock
        val hwnd = runCatching { Native.getWindowPointer(owner) }.getOrNull()
        if (hwnd == null || Pointer.nativeValue(hwnd) == 0L) {
            current.value = State.Unavailable
            return@withLock
        }
        val control = MeloXSystemMediaControls()
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "MeloX Windows SMTC").apply { isDaemon = true } }
            .asCoroutineDispatcher()
        try {
            val code = withContext(worker) {
                val dll = loaded ?: return@withContext -1
                driveWindowsSmtc(
                    NativeWindowsSmtcBackend(dll, hwnd),
                    eligible = { withContext(Dispatchers.Main.immediate) { eligibleNow() } },
                    snapshot = { withContext(Dispatchers.Main.immediate) {
                        if (eligibleNow()) control.snapshot().windowsFrame() else null
                    } },
                    dispatch = { event -> withContext(Dispatchers.Main.immediate) {
                        // A source/queue occurrence/consent change after polling must not act on a different song.
                        if (eligibleNow()) {
                            val request = event.allowedBy(control.snapshot().windowsFrame())
                            if (request != null && eligibleNow()) control.execute(event.revision, request)
                        }
                    } },
                    pause = { delay(140) },
                    onOpened = { if (wanted.value == permission && contextEpoch() == ticket.epoch) current.value = State.Connected },
                )
            }
            revokeChangedContext()
            current.value = if (wanted.value == permission && code < 0) State.Unavailable else State.Off
            if (code < 0) logInfo("MeloXWindowsSMTC", "SMTC not available (HRESULT 0x"+code.toUInt().toString(16)+")")
        } catch (cancelled: CancellationException) {
            current.value = State.Off
            throw cancelled
        } catch (_: Exception) {
            current.value = if (wanted.value == permission) State.Unavailable else State.Off
        } catch (_: LinkageError) {
            current.value = if (wanted.value == permission) State.Unavailable else State.Off
        } finally {
            worker.close()
        }
    }
}

internal class NativeWindowsSmtcBackend(private val api: MeloXSmtcNativeV3, private val hwnd: Pointer) : WindowsSmtcBackend {
    private val revision = LongByReference()
    private val positionUs = LongByReference()
    override fun open() = api.MeloXSmtcOpen(hwnd)
    override fun publish(frame: WindowsSmtcFrame) = api.MeloXSmtcPublish(
        frame.revision, frame.status, frame.buttons, frame.seekDurationUs, frame.positionUs,
        WString(frame.title), frame.title.length, WString(frame.artist), frame.artist.length,
    )
    override fun publishTimeline(revision: Long, durationUs: Long, positionUs: Long) =
        api.MeloXSmtcSetTimeline(revision, durationUs, positionUs)
    override fun read(): WindowsSmtcRead = when (val code = api.MeloXSmtcPoll(revision, positionUs)) {
        0 -> WindowsSmtcRead.Empty
        WindowsSmtcPlay, WindowsSmtcPause, WindowsSmtcNext, WindowsSmtcPrevious ->
            WindowsSmtcRead.Event(WindowsSmtcEvent(revision.value, code))
        WindowsSmtcSeekPosition ->
            WindowsSmtcRead.Event(WindowsSmtcEvent(revision.value, code, positionUs.value))
        else -> WindowsSmtcRead.Failed(if (code < 0) code else -1)
    }
    override fun close() = api.MeloXSmtcClose()
}
