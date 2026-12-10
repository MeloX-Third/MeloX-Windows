package melox.settings

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Android b02c6624 font scope, including the legacy boolean upgrade. */
class FontScopePreferenceTest {
    @AfterTest fun cleanup() = MeloXSettingsPreferences.reset()

    @Test fun scopeSelectsTheUiAndLyricFacesSeparately() {
        assertFalse(MeloXFontPolicy.usesSystemUiFont(MeloXFontPolicy.SCOPE_OFF))
        assertTrue(MeloXFontPolicy.usesBundledLyricFont(MeloXFontPolicy.SCOPE_OFF))
        assertTrue(MeloXFontPolicy.usesSystemUiFont(MeloXFontPolicy.SCOPE_NON_LYRICS))
        assertTrue(MeloXFontPolicy.usesBundledLyricFont(MeloXFontPolicy.SCOPE_NON_LYRICS))
        assertTrue(MeloXFontPolicy.usesSystemUiFont(MeloXFontPolicy.SCOPE_ALL))
        assertTrue(MeloXFontPolicy.usesSystemLyricFont(MeloXFontPolicy.SCOPE_ALL))
    }

    @Test fun legacyBooleanUpgradesWithoutChangingLyrics() {
        assertEquals(MeloXFontPolicy.SCOPE_OFF, MeloXFontPolicy.resolve(null, false))
        assertEquals(MeloXFontPolicy.SCOPE_NON_LYRICS, MeloXFontPolicy.resolve(null, true))
        assertEquals(MeloXFontPolicy.SCOPE_ALL, MeloXFontPolicy.resolve("all", false))
        assertEquals(MeloXFontPolicy.SCOPE_NON_LYRICS, MeloXFontPolicy.resolve("unknown", true))
    }

    @Test fun choosingAScopeKeepsTheLegacyToggleReadable() {
        MeloXSettingsPreferences.setString("system_font_scope", MeloXFontPolicy.SCOPE_ALL)
        assertEquals(MeloXFontPolicy.SCOPE_ALL, MeloXSettingsRuntime.systemFontScope)
        assertTrue(MeloXSettingsRuntime.systemFontEnabled)
        assertTrue(MeloXSettingsPreferences.boolean("system_font"))

        MeloXSettingsRuntime.systemFontScope = MeloXFontPolicy.SCOPE_OFF
        MeloXSettingsRuntime.initialize(force = true)
        assertEquals(MeloXFontPolicy.SCOPE_ALL, MeloXSettingsRuntime.systemFontScope)

        MeloXSettingsPreferences.setBoolean("system_font", false)
        assertEquals(MeloXFontPolicy.SCOPE_OFF, MeloXSettingsRuntime.systemFontScope)
        assertFalse(MeloXFontPolicy.usesSystemLyricFont(MeloXSettingsRuntime.systemFontScope))
    }
}
