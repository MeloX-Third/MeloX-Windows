package melox.plugin

import melox.music.model.SourceId
import org.json.JSONObject
import kotlin.test.*

class PluginManifestBaselineTest {
    private fun base(id: String = "example.baseline") = JSONObject()
        .put("id", id).put("name", "Baseline").put("version", "1.0.0").put("apiVersion", 1)
        .put("entry", "index.js").put("capabilities", org.json.JSONArray())

    @Test fun parsesUiSessionPlaylistAndMediaPermissions() {
        val ui = JSONObject().put("type", "session").put("domains", listOf("example.com"))
            .put("fields", listOf("token", "refresh")).put("cookieHeader", "sid={token}")
        val manifest = PluginManifestParser.parse(base()
            .put("capabilities", listOf("ui", "authentication", "playlistWrite", "playlistCreate", "playlistRename",
                "playlistDelete", "playlistRemoveMember", "playlistReorder"))
            .put("networkDomains", listOf("example.com"))
            .put("mediaDomainSuffixes", listOf("audio.example.com"))
            .put("authentication", ui)
            .put("contributions", listOf(JSONObject().put("id", "settings").put("title", "Settings").put("slot", "services")))
            .toString())
        assertEquals(setOf("token", "refresh"), manifest.authentication?.fields?.toSet())
        assertEquals("Cookie", manifest.authentication?.header)
        assertEquals(listOf(PluginUiSlot.Services), manifest.contributions.map { it.slot })
        assertTrue(PluginCapability.PlaylistReorder in manifest.capabilities)
        assertEquals(setOf("audio.example.com"), manifest.mediaDomainSuffixes)
        assertTrue(PluginPermissions.describe(manifest).contains("歌单排序"))
    }

    @Test fun uiContributionsMustMatchCapability() {
        val contribution = JSONObject().put("id", "settings").put("title", "Settings").put("slot", "settings")
        assertFails { PluginManifestParser.parse(base().put("capabilities", listOf("ui"))
            .put("contributions", listOf(contribution)).toString()) }
        assertFails { PluginManifestParser.parse(base().put("capabilities", listOf("search"))
            .put("contributions", listOf(contribution)).toString()) }
        assertFails { PluginManifestParser.parse(base().put("capabilities", listOf("ui"))
            .put("contributions", listOf(JSONObject(contribution.toString()).put("slot", "unknown"))).toString()) }
    }

    @Test fun lanPluginsAreUiOnlyAndMutuallyExclusive() {
        val contribution = JSONObject().put("id", "nas").put("title", "NAS").put("slot", "services")
        val lan = base().put("capabilities", listOf("ui")).put("lanTokenHeader", "X-Nas-Token")
            .put("contributions", listOf(contribution))
        val manifest = PluginManifestParser.parse(lan.toString())
        assertTrue(manifest.usesLan)
        assertEquals("X-Nas-Token", manifest.lanTokenHeader)
        assertFails { PluginManifestParser.parse(JSONObject(lan.toString()).put("lanCookie", "sid").toString()) }
        assertFails { PluginManifestParser.parse(JSONObject(lan.toString()).put("networkDomains", listOf("example.com")).toString()) }
        assertFails { PluginManifestParser.parse(base().put("capabilities", listOf("ui", "resolver"))
            .put("lanTokenHeader", "X-Nas-Token").put("contributions", listOf(contribution)).toString()) }
    }

    @Test fun mediaSuffixesRejectPublicSecondLevelDomains() {
        PluginManifestParser.parse(base().put("mediaDomainSuffixes", listOf("example.com")).toString())
        for (suffix in listOf("com.cn", "*.example.com", "localhost")) {
            assertFails { PluginManifestParser.parse(base().put("mediaDomainSuffixes", listOf(suffix)).toString()) }
        }
    }

    @Test fun localMediaPluginsCannotRequestNetworkAccess() {
        val manifest = PluginManifestParser.parse(base().put("capabilities", listOf("localMedia")).toString())
        assertTrue(PluginCapability.LocalMedia in manifest.capabilities)
        assertFails { PluginManifestParser.parse(base().put("capabilities", listOf("localMedia"))
            .put("networkDomains", listOf("example.com")).toString()) }
        assertFails { PluginManifestParser.parse(base().put("capabilities", listOf("localMedia"))
            .put("mediaDomainSuffixes", listOf("example.com")).toString()) }
    }

    @Test fun permissionExpansionIncludesSuffixesLanAndUiSlots() {
        val source = SourceId.parse("plugin:example.permissions")!!
        fun manifest(capabilities: Set<PluginCapability> = emptySet(), slots: List<PluginUiEntry> = emptyList(),
            suffixes: Set<String> = emptySet(), lan: String? = null) = PluginManifest(source, "Permissions",
            "1.0.0", 1, "index.js", capabilities, emptySet(), contributions = slots,
            lanTokenHeader = lan, mediaDomainSuffixes = suffixes)
        val base = manifest()
        assertTrue(PluginPermissions.expands(base, manifest(capabilities = setOf(PluginCapability.PlaylistDelete))))
        assertTrue(PluginPermissions.expands(base, manifest(suffixes = setOf("example.com"))))
        assertTrue(PluginPermissions.expands(base, manifest(slots = listOf(PluginUiEntry("settings", "Settings", PluginUiSlot.Services)))))
        assertTrue(PluginPermissions.expands(base, manifest(lan = "X-Nas-Token")))
        assertFalse(PluginPermissions.expands(manifest(capabilities = setOf(PluginCapability.Search)), base))
    }
}
