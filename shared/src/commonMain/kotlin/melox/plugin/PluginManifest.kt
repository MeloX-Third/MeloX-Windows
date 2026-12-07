package melox.plugin

import melox.music.model.SourceId
import org.json.JSONObject
import java.net.IDN
import java.net.URI
import java.util.Locale

data class PluginManifest(
    val sourceId: SourceId, val name: String, val version: String, val apiVersion: Int,
    val entry: String, val capabilities: Set<PluginCapability>, val networkDomains: Set<String>,
    val authentication: PluginAuthentication? = null, val author: String? = null, val homepage: String? = null,
    val contributions: List<PluginUiEntry> = emptyList(),
    val lanCookie: String? = null, val lanTokenHeader: String? = null,
    val mediaDomainSuffixes: Set<String> = emptySet(),
) {
    val usesLan: Boolean get() = lanCookie != null || lanTokenHeader != null

    val isMusicSource: Boolean get() = capabilities.any { it in setOf(PluginCapability.Search,
        PluginCapability.Playback, PluginCapability.Lyrics, PluginCapability.Playlists, PluginCapability.Albums,
        PluginCapability.Artists, PluginCapability.Rankings, PluginCapability.HomeFeed,
        PluginCapability.UserLibrary, PluginCapability.Favorites, PluginCapability.PlaylistWrite) }
}

data class PluginAuthentication(val type: String, val header: String = "Authorization", val prefix: String = "Bearer ",
    val domains: Set<String> = emptySet(), val oauth: PluginOAuthConfiguration? = null,
    val fields: List<String> = emptyList(), val loginDomains: Set<String> = emptySet(),
    val cookieHeader: String? = null, val cookieImport: Boolean = false)
data class PluginOAuthConfiguration(val authorizationEndpoint: String, val tokenEndpoint: String,
    val clientId: String, val scopes: List<String>)

enum class PluginCapability(val wireName: String, val methods: Set<String>) {
    UserInterface("ui", setOf("uiPage", "uiAction")),
    LocalMedia("localMedia", emptySet()),
    Search("search", setOf("search")), Playback("playback", setOf("resolvePlayback")), Lyrics("lyrics", setOf("lyrics")),
    Playlists("playlists", setOf("playlists", "searchPlaylists", "playlistDetail")),
    PlaylistWrite("playlistWrite", setOf("writablePlaylists", "addTrackToPlaylist")),
    PlaylistCreate("playlistCreate", setOf("createPlaylist")),
    PlaylistRename("playlistRename", setOf("renamePlaylist")),
    PlaylistDelete("playlistDelete", setOf("deletePlaylist")),
    PlaylistRemoveMember("playlistRemoveMember", setOf("removePlaylistMember")),
    PlaylistReorder("playlistReorder", setOf("movePlaylistMember")),
    Albums("albums", setOf("searchAlbums", "albumDetail")), Artists("artists", setOf("searchArtists", "artistDetail")),
    Rankings("rankings", setOf("rankings", "rankingTracks")), HomeFeed("homeFeed", setOf("homeFeed")),
    UserLibrary("userLibrary", setOf("accountSummary", "userPlaylists", "savedAlbums", "followedArtists")),
    Favorites("favorites", setOf("isFavorite", "setFavorite")), Authentication("authentication", setOf("authenticationStatus")),
    Download("download", setOf("resolveDownload")), Resolver("resolver", setOf("resolveFallback"));
}

/** Manifest v1 from Android 70f69074. Parsing never authorizes execution. */
object PluginManifestParser {
    private val pathSegment = Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,127}")

    fun parse(json: String): PluginManifest {
        PluginJson.check(json, 32 * 1024)
        val value = JSONObject(json)
        listOf("id", "name", "version", "entry").forEach { require(value.opt(it) is String) { "manifest field must be a string: $it" } }
        val source = requireNotNull(SourceId.parse("plugin:${value.getString("id")}")) { "invalid plugin id" }
        val name = value.getString("name").trim()
        require(name.isNotEmpty() && value.getString("name").length <= 120) { "invalid plugin name" }
        val version = value.getString("version")
        require(version.length <= 80 && PluginVersion.valid(version)) { "invalid plugin version" }
        require(value.opt("apiVersion") is Number && value.getDouble("apiVersion") == 1.0) { "unsupported plugin API version" }
        require(value.getInt("apiVersion") == 1) { "unsupported plugin API version" }
        val entry = value.getString("entry")
        require(entry.length <= 512 && entry.endsWith(".js") && entry.split('/').all(pathSegment::matches)) { "invalid plugin entry path" }
        val rawCapabilities = value.getJSONArray("capabilities")
        require(rawCapabilities.length() <= PluginCapability.entries.size) { "too many capabilities" }
        val capabilities = buildSet {
            for (i in 0 until rawCapabilities.length()) {
                require(rawCapabilities.opt(i) is String) { "capability must be a string" }
                val wire = rawCapabilities.getString(i)
                val capability = PluginCapability.entries.firstOrNull { it.wireName == wire }
                    ?: throw IllegalArgumentException("unsupported capability")
                require(add(capability)) { "duplicate capability" }
            }
        }
        val rawDomains = value.optJSONArray("networkDomains")
        require(!value.has("networkDomains") || rawDomains != null) { "networkDomains must be an array" }
        require(rawDomains == null || rawDomains.length() <= 32) { "too many network domains" }
        val domains = buildSet<String> {
            if (rawDomains != null) for (i in 0 until rawDomains.length()) {
                require(rawDomains.opt(i) is String) { "network domain must be a string" }
                val domain = rawDomains.getString(i)
                val normalized = runCatching { IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES) }
                    .getOrElse { throw IllegalArgumentException("invalid network domain") }.lowercase(Locale.ROOT)
                require(domain == normalized && normalized.length <= 253 && '.' in normalized &&
                    normalized.split('.').all { it.isNotEmpty() && it.length <= 63 } && normalized.any { it in 'a'..'z' }) {
                    "invalid network domain"
                }
                require(add(normalized)) { "duplicate network domain" }
            }
        }
        val rawSuffixes = value.optJSONArray("mediaDomainSuffixes")
        require(!value.has("mediaDomainSuffixes") || rawSuffixes != null) { "mediaDomainSuffixes must be an array" }
        require(rawSuffixes == null || rawSuffixes.length() <= 8) { "too many media domain suffixes" }
        val mediaDomainSuffixes = buildSet<String> {
            if (rawSuffixes != null) for (i in 0 until rawSuffixes.length()) {
                require(rawSuffixes.opt(i) is String) { "media domain suffix must be a string" }
                val suffix = rawSuffixes.getString(i)
                val normalized = runCatching { IDN.toASCII(suffix, IDN.USE_STD3_ASCII_RULES) }
                    .getOrElse { throw IllegalArgumentException("invalid media domain suffix") }.lowercase(Locale.ROOT)
                val labels = normalized.split('.')
                val secondLevelPublic = labels.size == 2 && labels[1].length == 2 &&
                    labels[0] in setOf("com", "net", "org", "gov", "edu", "ac", "co")
                require(suffix == normalized && normalized.length <= 128 && labels.size >= 2 && !secondLevelPublic &&
                    labels.all { it.isNotEmpty() && it.length <= 63 } && normalized.any { it in 'a'..'z' }) {
                    "invalid media domain suffix"
                }
                require(add(normalized)) { "duplicate media domain suffix" }
            }
        }
        val authentication = if (value.has("authentication")) {
            require(PluginCapability.Authentication in capabilities) { "authentication capability is required" }
            parseAuthentication(value.getJSONObject("authentication"), domains)
        } else null
        require(PluginCapability.Authentication !in capabilities || authentication != null) { "authentication configuration is required" }
        val author = if (value.has("author")) {
            require(value.opt("author") is String)
            value.getString("author").also { require(it.isNotBlank() && it.length <= 120) }
        } else null
        val homepage = if (value.has("homepage")) {
            require(value.opt("homepage") is String)
            value.getString("homepage").also {
                val uri = URI(it)
                require(it.length <= 2048 && uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null)
            }
        } else null
        require(value.has("contributions") == (PluginCapability.UserInterface in capabilities)) {
            "UI contributions must match the ui capability"
        }
        val contributions = if (value.has("contributions")) PluginUiContract.entries(value.getJSONArray("contributions")) else emptyList()
        val lanCookie = if (value.has("lanCookie")) {
            require(value.opt("lanCookie") is String && value.getString("lanCookie").matches(Regex("[A-Za-z0-9_-]{1,64}")))
            require(domains.isEmpty() && authentication == null && PluginCapability.UserInterface in capabilities &&
                PluginCapability.Resolver !in capabilities) { "invalid LAN cookie policy" }
            value.getString("lanCookie")
        } else null
        val lanTokenHeader = if (value.has("lanTokenHeader")) {
            require(lanCookie == null && domains.isEmpty() && authentication == null &&
                PluginCapability.UserInterface in capabilities && PluginCapability.Resolver !in capabilities) {
                "invalid LAN token policy"
            }
            val header = value.opt("lanTokenHeader") as? String ?: error("invalid LAN token header")
            require(header.matches(Regex("[A-Za-z0-9-]{1,64}")) && header.lowercase(Locale.ROOT) !in setOf(
                "host", "cookie", "connection", "content-length", "transfer-encoding",
                "proxy-authorization", "proxy-connection", "upgrade")) { "invalid LAN token header" }
            header
        } else null
        if (lanCookie != null || lanTokenHeader != null) {
            require(mediaDomainSuffixes.isEmpty()) { "LAN plugins cannot use public media domain suffixes" }
        }
        if (PluginCapability.LocalMedia in capabilities) {
            require(domains.isEmpty() && mediaDomainSuffixes.isEmpty() && authentication == null &&
                lanCookie == null && lanTokenHeader == null && PluginCapability.Resolver !in capabilities) {
                "local media plugins cannot use network access"
            }
        }
        return PluginManifest(source, name, version, 1, entry, capabilities, domains, authentication, author, homepage,
            contributions, lanCookie, lanTokenHeader, mediaDomainSuffixes)
    }

    private fun parseAuthentication(auth: JSONObject, networkDomains: Set<String>): PluginAuthentication {
        require(auth.opt("type") is String) { "authentication type must be a string" }
        fun string(key: String): String { require(auth.opt(key) is String); return auth.getString(key) }
        fun domainSet(key: String): Set<String> {
            val requested = auth.getJSONArray(key)
            require(requested.length() in 1..32)
            val values = (0 until requested.length()).map { require(requested.opt(it) is String); requested.getString(it) }.toSet()
            require(values.size == requested.length() && values.all { it in networkDomains }) { "credential domain permission denied" }
            return values
        }
        when (val type = string("type")) {
            "none" -> return PluginAuthentication("none")
            "apiToken", "oauth2Pkce" -> {
                val oauthMode = type == "oauth2Pkce"
                val header = if (oauthMode) "Authorization" else string("header")
                val prefix = if (oauthMode) "Bearer " else string("prefix")
                require(header.matches(Regex("[A-Za-z0-9-]{1,80}")) && header.lowercase(Locale.ROOT) !in setOf(
                    "host", "connection", "content-length", "transfer-encoding", "proxy-authorization",
                    "proxy-connection", "upgrade")) { "invalid credential header" }
                require(prefix.length <= 80 && prefix.all { it.code in 32..126 }) { "invalid credential prefix" }
                val domains = domainSet("domains")
                if (header.equals("Cookie", ignoreCase = true)) {
                    require(domains.size == 1 && prefix.matches(Regex("[A-Za-z0-9_-]{1,64}="))) {
                        "invalid cookie credential policy"
                    }
                }
                val oauth = if (oauthMode) {
                    require(listOf("clientSecret", "client_secret", "redirectUri", "grantType").none(auth::has)) {
                        "unsupported OAuth option"
                    }
                    fun endpoint(key: String): String = string(key).also {
                        val uri = URI(it)
                        require(it.length <= 2048 && uri.scheme == "https" && uri.port in setOf(-1, 443) &&
                            uri.host in networkDomains && uri.rawUserInfo == null && uri.rawFragment == null && uri.rawQuery == null) {
                            "invalid OAuth endpoint"
                        }
                    }
                    val client = string("clientId").also { require(it.isNotBlank() && it.length <= 512 && it.all { c -> c.code in 33..126 }) }
                    val rawScopes = auth.getJSONArray("scopes")
                    require(rawScopes.length() <= 32)
                    val scopes = (0 until rawScopes.length()).map { i ->
                        require(rawScopes.opt(i) is String)
                        rawScopes.getString(i).also { scope -> require(scope.length in 1..128 && scope.all { it.code in 33..126 && it != '"' && it != '\\' }) }
                    }
                    require(scopes.distinct().size == scopes.size)
                    PluginOAuthConfiguration(endpoint("authorizationEndpoint"), endpoint("tokenEndpoint"), client, scopes)
                } else null
                return PluginAuthentication(if (oauthMode) "oauth2Pkce" else "apiToken", header, prefix, domains, oauth)
            }
            "session" -> {
                val domains = domainSet("domains")
                val loginDomains = if (auth.has("loginDomains")) {
                    val raw = auth.getJSONArray("loginDomains")
                    require(raw.length() <= 32)
                    val values = (0 until raw.length()).map { require(raw.opt(it) is String); raw.getString(it) }.toSet()
                    require(values.size == raw.length() && values.all { it in networkDomains }) { "login domain permission denied" }
                    values
                } else emptySet()
                val rawFields = auth.getJSONArray("fields")
                require(rawFields.length() in 1..16) { "session fields required" }
                val fields = (0 until rawFields.length()).map {
                    require(rawFields.opt(it) is String)
                    rawFields.getString(it).also { field -> require(field.matches(Regex("[A-Za-z0-9_.-]{1,64}"))) { "invalid session field" } }
                }.also { require(it.distinct().size == it.size) { "duplicate session field" } }
                val cookieHeader = if (auth.has("cookieHeader")) {
                    require(auth.opt("cookieHeader") is String) { "cookieHeader must be a string" }
                    auth.getString("cookieHeader").also { template ->
                        require(template.isNotBlank() && template.length <= 1024 && template.all { it.code in 32..126 }) {
                            "invalid cookieHeader"
                        }
                    }
                } else null
                val cookieImport = if (auth.has("cookieImport")) {
                    require(auth.opt("cookieImport") is Boolean) { "cookieImport must be a boolean" }
                    auth.getBoolean("cookieImport")
                } else false
                return PluginAuthentication(
                    type = "session",
                    header = if (cookieHeader != null) "Cookie" else "Authorization",
                    prefix = "",
                    domains = domains,
                    fields = fields,
                    loginDomains = loginDomains,
                    cookieHeader = cookieHeader,
                    cookieImport = cookieImport,
                )
            }
            else -> error("unsupported authentication mode")
        }
    }
}
