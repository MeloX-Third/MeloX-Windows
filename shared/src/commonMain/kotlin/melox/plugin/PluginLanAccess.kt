package melox.plugin

import java.net.InetAddress
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

internal class PluginLanAccess(val origin: HttpUrl?, val header: String, val credential: String?) {
    private val address = origin?.let { url -> InetAddress.getByAddress(url.host.split('.').map { it.toInt().toByte() }.toByteArray()) }
    val dns = Dns { host ->
        require(origin != null && origin.host == host && address != null) { "PERMISSION_DENIED" }
        listOf(address)
    }

    fun authorize(url: HttpUrl) {
        require(origin != null && url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port &&
            url.username.isEmpty() && url.password.isEmpty() && url.fragment == null && url.toString().length <= 4096) {
            "PERMISSION_DENIED"
        }
    }

    companion object {
        fun parse(raw: String): HttpUrl {
            val address = raw.trim()
            require(address.length <= 256 && IPV4_ORIGIN.matches(address)) { "INVALID_ARGUMENT" }
            val url = address.toHttpUrl()
            val host = address.substringAfter("://").substringBefore('/').substringBefore(':')
            val octets = host.split('.').mapNotNull(String::toIntOrNull)
            require(octets.size == 4 && octets.all { it in 0..255 } && octets.joinToString(".") == url.host &&
                (octets[0] == 10 || octets[0] == 172 && octets[1] in 16..31 ||
                octets[0] == 192 && octets[1] == 168)) { "INVALID_ARGUMENT" }
            return url
        }

        private val IPV4_ORIGIN = Regex("https?://(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?::[0-9]{1,5})?/?")
    }
}
