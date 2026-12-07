package melox.plugin

import okhttp3.Cookie
import okhttp3.HttpUrl

/** Runtime-local login state. Only the broker and the credential vault can consume cookie values. */
internal class PluginLoginJar(private val now: () -> Long = System::currentTimeMillis) {
    private data class Key(val name: String, val domain: String, val path: String)
    private val cookies = linkedMapOf<Key, Cookie>()
    private var started: Long? = null

    @Synchronized
    fun capture(url: HttpUrl, headers: List<String>) {
        val current = now()
        prune(current)
        for (header in headers) {
            val cookie = Cookie.parse(url, header) ?: continue
            if (!cookie.name.matches(cookieName) || cookie.value.length > 4096 ||
                cookie.value.any { it.code !in 32..126 || it == ';' }) continue
            val key = Key(cookie.name, cookie.domain, cookie.path)
            if (cookie.expiresAt <= current || cookie.value.isEmpty()) cookies.remove(key)
            else if (cookies.size < 32 || key in cookies) {
                if (started == null) started = current
                cookies[key] = cookie
            }
        }
    }

    @Synchronized
    fun matching(url: HttpUrl): Map<String, String> {
        prune(now())
        val matches = cookies.values.filter { it.matches(url) }.sortedByDescending { it.path.length }
        return buildMap { matches.forEach { if (it.name !in this) put(it.name, it.value) } }
    }

    @Synchronized
    fun valueForCommit(name: String): String? {
        require(name.matches(cookieName)) { "INVALID_ARGUMENT" }
        prune(now())
        val values = cookies.values.filter { it.name == name }.map { it.value }.distinct()
        require(values.size <= 1) { "INVALID_ARGUMENT" }
        return values.singleOrNull()
    }

    @Synchronized
    fun clear() {
        cookies.clear()
        started = null
    }

    private fun prune(current: Long) {
        if (started?.let { current < it || current - it >= 10 * 60_000L } == true) clear()
        cookies.entries.removeIf { it.value.expiresAt <= current }
        if (cookies.isEmpty()) started = null
    }

    private companion object {
        val cookieName = Regex("[A-Za-z0-9_.-]{1,128}")
    }
}
