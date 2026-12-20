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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal interface MeloXSmtcNativeV2 : StdCallLibrary {
    fun MeloXSmtcAbiVersion(): Int
    fun MeloXSmtcOpen(hwnd: Pointer): Int
    fun MeloXSmtcPublish(revision: Long, status: Int, buttons: Int,
        title: WString, titleLength: Int, artist: WString, artistLength: Int): Int
    fun MeloXSmtcPoll(revision: LongByReference): Int
    fun MeloXSmtcClose(): Int
}

internal object MeloXWindowsMediaSession {
    private const val Resource = "/desktop-native/windows-x64/melox_smtc.dll"
    private val mutex = Mutex()

    internal enum class State { Off, Connected, Unavailable }

    // This experimental permission is deliberately session-only and is never restored
    // from another profile or an earlier app instance.
    private val wanted = MutableStateFlow(false)
    val enabled = wanted.asStateFlow()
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
        wanted.value = value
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
            Native.load(dll.absolutePath, MeloXSmtcNativeV2::class.java).takeIf { it.MeloXSmtcAbiVersion() == 2 }
        }.getOrNull()
    }

    suspend fun bind(owner: Window, visible: () -> Boolean) = mutex.withLock {
        if (!wanted.value || !visible()) return@withLock
        if (!packagedSupported) { current.value = State.Unavailable; return@withLock }
        // Called by the actual main Compose Window, not its tray/lyrics/child windows.
        while (currentCoroutineContext().isActive && visible() && !owner.isDisplayable) delay(80)
        if (!wanted.value || !visible() || !owner.isDisplayable) return@withLock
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
                fun eligibleNow(): Boolean = wanted.value && visible() && owner.isDisplayable
                driveWindowsSmtc(
                    NativeWindowsSmtcBackend(dll, hwnd),
                    eligible = { withContext(Dispatchers.Main.immediate) { eligibleNow() } },
                    snapshot = { withContext(Dispatchers.Main.immediate) {
                        if (eligibleNow()) control.snapshot().windowsFrame() else null
                    } },
                    dispatch = { event -> withContext(Dispatchers.Main.immediate) {
                        // A source/queue occurrence/consent change after polling must not act on a different song.
                        if (eligibleNow()) {
                            event.allowedBy(control.snapshot().windowsFrame())?.let { control.execute(event.revision, it) }
                        }
                    } },
                    pause = { delay(140) },
                    onOpened = { current.value = State.Connected },
                )
            }
            current.value = if (wanted.value && code < 0) State.Unavailable else State.Off
            if (code < 0) logInfo("MeloXWindowsSMTC", "SMTC not available (HRESULT 0x"+code.toUInt().toString(16)+")")
        } catch (cancelled: CancellationException) {
            current.value = State.Off
            throw cancelled
        } catch (_: Exception) {
            current.value = if (wanted.value) State.Unavailable else State.Off
        } catch (_: LinkageError) {
            current.value = if (wanted.value) State.Unavailable else State.Off
        } finally {
            worker.close()
        }
    }
}

internal class NativeWindowsSmtcBackend(private val api: MeloXSmtcNativeV2, private val hwnd: Pointer) : WindowsSmtcBackend {
    private val revision = LongByReference()
    override fun open() = api.MeloXSmtcOpen(hwnd)
    override fun publish(frame: WindowsSmtcFrame) = api.MeloXSmtcPublish(
        frame.revision, frame.status, frame.buttons,
        WString(frame.title), frame.title.length, WString(frame.artist), frame.artist.length,
    )
    override fun read(): WindowsSmtcRead = when (val code = api.MeloXSmtcPoll(revision)) {
        0 -> WindowsSmtcRead.Empty
        WindowsSmtcPlay, WindowsSmtcPause, WindowsSmtcNext, WindowsSmtcPrevious ->
            WindowsSmtcRead.Event(WindowsSmtcEvent(revision.value, code))
        else -> WindowsSmtcRead.Failed(if (code < 0) code else -1)
    }
    override fun close() = api.MeloXSmtcClose()
}
