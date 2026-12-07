package melox.plugin

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import melox.music.model.SourceId
import org.json.JSONObject

class DesktopPluginLanTest {
    @Test fun originChangeAndRevocationInvalidateExistingSession() {
        org.junit.Assume.assumeTrue(com.sun.jna.Platform.isWindows())
        val base = Files.createTempDirectory("plugin-nas").toFile()
        val source = requireNotNull(SourceId.parse("plugin:example.nas"))
        val manifest = PluginManifest(source, "NAS", "1.0.0", 1, "index.js", setOf(PluginCapability.UserInterface),
            emptySet(), lanCookie = "session")
        try {
            val store = DesktopPluginLan(manifest, base)
            assertNull(store.capture().access.origin)
            store.save("http://192.168.1.10:5666")
            val authorized = store.capture()
            val login = store.changeSession(authorized, JSONObject().put("value", "fixture-token"), signIn = true)
            assertNull(store.capture().access.credential)
            login()
            val signedIn = DesktopPluginLan(manifest, base).capture()
            assertEquals("session=fixture-token", signedIn.access.credential)
            assertFalse(store.current(authorized))
            assertTrue(store.current(signedIn))
            assertNull(DesktopPluginLan(manifest.copy(lanCookie = "new-session"), base).capture().access.credential)
            assertFalse(base.walkTopDown().filter { it.extension == "dpapi" }.single().readBytes().toString(Charsets.UTF_8).contains("fixture-token"))
            store.save("http://192.168.1.11:5666")
            assertFalse(store.current(signedIn))
            assertNull(store.capture().access.credential)
            assertFailsWith<IllegalStateException> { login() }
            val changed = store.capture()
            store.save(null)
            assertFalse(store.current(changed))
            assertNull(store.capture().access.origin)
        } finally { base.deleteRecursively() }
    }
}
