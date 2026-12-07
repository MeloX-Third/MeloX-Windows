package melox.plugin

import java.io.Closeable
import java.net.Proxy
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal class PluginMediaHttpException(val status: Int) : java.io.IOException("PLUGIN_MEDIA_HTTP_$status")

/** Invocation-owned transport. No shared cookies, proxy, authenticators or application interceptors. */
class PluginHttpBroker internal constructor(
    private val manifest: PluginManifest,
    private val accountCurrent: () -> Boolean = { true },
    internalTransport: okhttp3.Interceptor? = null,
    private val credential: PluginCredentialLease? = null,
    internalDns: okhttp3.Dns? = null,
    internalTls: Pair<javax.net.ssl.SSLSocketFactory, javax.net.ssl.X509TrustManager>? = null,
    private val lan: PluginLanAccess? = null,
) : Closeable {
    init {
        require(credential == null || credential.source == manifest.sourceId) { "credential source mismatch" }
        require(lan == null || manifest.usesLan && credential == null) { "PERMISSION_DENIED" }
    }
    private val requests = AtomicInteger()
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var closed = false
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(5, TimeUnit.SECONDS).connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS)
        .dns(lan?.dns ?: internalDns ?: PluginPublicDns(manifest.networkDomains, manifest.mediaDomainSuffixes)).apply {
            // Internal deterministic transport fixtures; production uses the isolated client above.
            internalTransport?.let(::addInterceptor)
            internalTls?.let { (factory, trust) -> sslSocketFactory(factory, trust) }
        }.build()

    fun request(json: String): String = request(json, null)

    internal fun request(json: String, loginJar: PluginLoginJar?): String {
        checkCurrent()
        require(json.toByteArray(Charsets.UTF_8).size <= 48 * 1024) { "request too large" }
        PluginJson.check(json, 48 * 1024)
        val input = JSONObject(json)
        require(input.opt("url") is String && (!input.has("method") || input.opt("method") is String) &&
            (!input.has("body") || input.opt("body") is String) && (!input.has("headers") || input.opt("headers") is JSONObject) &&
            (!input.has("bindings") || input.opt("bindings") is JSONArray) &&
            (!input.has("responseEncoding") || input.opt("responseEncoding") is String)) { "invalid HTTP request model" }
        val responseEncoding = input.optString("responseEncoding", "utf8")
        require(responseEncoding in setOf("utf8", "base64")) { "invalid responseEncoding" }
        val wantsCredential = if (input.has("credential")) {
            require(input.opt("credential") == "active") { "unknown credential reference" }
            true
        } else false
        val jar = if (input.has("jar")) {
            require(input.opt("jar") == "login" && !wantsCredential) { "INVALID_ARGUMENT" }
            requireNotNull(loginJar) { "PERMISSION_DENIED" }
        } else null
        val responseLimit = responseLimit(input)
        val rawUrl = input.getString("url")
        val rawAuthority = rawUrl.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
        require(rawAuthority.isNotEmpty() && !rawAuthority.contains('{') && !rawAuthority.contains('}')) { "invalid URL" }
        var method = input.optString("method", "GET")
        val accountWrite = method in setOf("PUT", "DELETE") && wantsCredential &&
            manifest.authentication?.type in setOf("apiToken", "oauth2Pkce", "session")
        require(method == "GET" || method == "POST" || accountWrite ||
            (method == "DELETE" && lan != null && wantsCredential)) { "unsupported HTTP method" }
        val rawBody = input.optString("body", "")
        require(rawBody.toByteArray(Charsets.UTF_8).size <= 32 * 1024) { "request body too large" }
        var rawHeaders = input.optJSONObject("headers") ?: JSONObject()
        require(rawHeaders.length() <= 32) { "too many request headers" }
        val rawBindings = input.optJSONArray("bindings")

        val initialPreviewUrl = rawUrl.substringBefore('?').substringBefore('#').toHttpUrl()
        if (manifest.usesLan) requireNotNull(lan) { "PERMISSION_DENIED" }.authorize(initialPreviewUrl)
        else authorize(initialPreviewUrl)
        if (wantsCredential && lan == null) {
            val auth = manifest.authentication ?: error("credential permission denied")
            require(auth.type in setOf("apiToken", "oauth2Pkce", "session") && initialPreviewUrl.host in auth.domains) {
                "PERMISSION_DENIED"
            }
        }
        val jarHosts = manifest.authentication?.takeIf { it.type in setOf("apiToken", "session") }
            ?.let { it.domains + it.loginDomains }.orEmpty()
        if (jar != null) require(initialPreviewUrl.host in jarHosts) { "PERMISSION_DENIED" }

        val authFields = if (wantsCredential && lan == null) activeAuthFields() else null
        val cryptoContext = PluginBrokerCrypto.Context(
            nowMillis = System.currentTimeMillis(),
            authFields = authFields,
            jarCookies = jar?.matching(initialPreviewUrl),
            authAllowed = wantsCredential && manifest.authentication?.let { initialPreviewUrl.host in it.domains } == true,
            jarAllowed = jar != null,
        )
        val vars = PluginBrokerCrypto.evaluateBindings(rawBindings, cryptoContext)
        val (resolvedUrlString, urlUsedSecret) = PluginBrokerCrypto.resolve(rawUrl, cryptoContext, vars)
        var url = resolvedUrlString.toHttpUrl()
        require(url.scheme == initialPreviewUrl.scheme && url.host == initialPreviewUrl.host &&
            url.port == initialPreviewUrl.port && url.username.isEmpty() && url.password.isEmpty()) { "PERMISSION_DENIED" }
        val (body, bodyUsedSecret) = PluginBrokerCrypto.resolve(rawBody, cryptoContext, vars)
        require(body.toByteArray(Charsets.UTF_8).size <= 32 * 1024) { "request body too large" }
        var usedSecret = wantsCredential || urlUsedSecret || bodyUsedSecret || vars.isNotEmpty()

        val resolvedHeadersList = buildList {
            rawHeaders.keys().forEach { name ->
                require(rawHeaders.opt(name) is String) { "HTTP header must be a string" }
                require(name.lowercase(Locale.ROOT) !in forbiddenHeaders && !name.equals("Cookie", ignoreCase = true) &&
                    !name.equals(lan?.header, ignoreCase = true)) {
                    "forbidden request header"
                }
                val (resolved, headerSecret) = PluginBrokerCrypto.resolve(rawHeaders.getString(name), cryptoContext, vars)
                if (headerSecret) usedSecret = true
                require(resolved.length <= 4096 && '\r' !in resolved && '\n' !in resolved) { "request header too large" }
                add(name to resolved)
            }
        }
        val mediaType = resolveContentType(resolvedHeadersList)
        var sendHeaders = resolvedHeadersList.filterNot { it.first.equals("Content-Type", ignoreCase = true) }

        repeat(4) { redirect ->
            if (lan == null) authorize(url) else lan.authorize(url)
            checkCurrent()
            require(requests.incrementAndGet() <= MAX_REQUESTS) { "plugin request quota exceeded" }
            val builder = Request.Builder().url(url)
            sendHeaders.forEach { (name, value) -> builder.header(name, value) }
            if (wantsCredential) {
                val (name, value) = if (lan == null) credentialHeader(url, cryptoContext, vars)
                    else lan.header to checkNotNull(lan.credential) { "LOGIN_REQUIRED" }
                builder.header(name, value)
            } else if (jar != null) {
                val cookies = jar.matching(url).entries.joinToString("; ") { "${it.key}=${it.value}" }
                require(cookies.length <= 16 * 1024) { "INVALID_ARGUMENT" }
                if (cookies.isNotEmpty()) builder.header("Cookie", cookies)
            }
            when (method) {
                "POST" -> builder.post(body.toRequestBody(mediaType))
                "PUT" -> builder.put(body.toRequestBody(mediaType))
                "DELETE" -> {
                    if (body.isEmpty()) builder.method("DELETE", null)
                    else builder.method("DELETE", body.toRequestBody(mediaType))
                }
            }
            val call = client.newCall(builder.build())
            calls.add(call)
            try {
                checkCurrent()
                call.execute().use { response ->
                    checkCurrent()
                    jar?.capture(url, response.headers.values("Set-Cookie"))
                    if (response.code in setOf(301, 302, 303, 307, 308)) {
                        require(lan == null) { "PERMISSION_DENIED" }
                        val canFollow = !accountWrite && !usedSecret && redirect < 3
                        val next = response.header("Location")?.let(url::resolve)
                        if (jar != null && (!canFollow || next == null || next.host !in jarHosts ||
                                next.scheme != "https" || next.port != 443 || next.username.isNotEmpty() ||
                                next.password.isNotEmpty() || next.toString().length > 4096)) {
                            return buildResponseJson(response, responseLimit, responseEncoding)
                        }
                        require(canFollow) { "too many redirects" }
                        val destination = checkNotNull(next) { "invalid redirect" }
                        authorize(destination)
                        if (destination.host != url.host) sendHeaders = emptyList()
                        if (response.code == 303 || (method == "POST" && response.code in setOf(301, 302))) method = "GET"
                        url = destination
                    } else {
                        return buildResponseJson(response, responseLimit, responseEncoding)
                    }
                }
            } finally { calls.remove(call) }
        }
        error("too many redirects")
    }

    private fun buildResponseJson(response: okhttp3.Response, responseLimit: Int, responseEncoding: String): String {
        val effectiveLimit = if (responseEncoding == "base64") minOf(responseLimit, 90 * 1024) else responseLimit
        val rawBytes = bounded(requireNotNull(response.body), effectiveLimit)
        val bodyText = if (responseEncoding == "base64") java.util.Base64.getEncoder().encodeToString(rawBytes)
        else rawBytes.toString(Charsets.UTF_8)
        val responseHeaders = JSONObject()
        response.headers.names().filterNot { it.equals("set-cookie", ignoreCase = true) }.forEach {
            responseHeaders.put(it, response.header(it))
        }
        checkCurrent()
        return JSONObject().put("status", response.code).put("headers", responseHeaders)
            .put("body", bodyText).toString()
    }

    private fun activeAuthFields(): Map<String, String> {
        val auth = manifest.authentication ?: error("credential permission denied")
        val lease = credential ?: error("LOGIN_REQUIRED")
        require(lease.policy == auth) { "AUTH_EXPIRED" }
        val expiresAt = lease.expiresAt
        check(expiresAt == null || expiresAt > System.currentTimeMillis()) { "AUTH_EXPIRED" }
        return when (auth.type) {
            "session" -> lease.fields
            "apiToken", "oauth2Pkce" -> mapOf("token" to lease.token)
            else -> error("credential permission denied")
        }
    }

    private fun resolveContentType(headers: List<Pair<String, String>>): MediaType {
        val explicit = headers.lastOrNull { it.first.equals("Content-Type", ignoreCase = true) }?.second
            ?: return "application/json; charset=utf-8".toMediaType()
        val base = explicit.substringBefore(';').trim().lowercase(Locale.ROOT)
        require(base in allowedContentTypes) { "unsupported Content-Type" }
        return explicit.toMediaType()
    }

    private fun authorize(url: HttpUrl, allowMediaSuffix: Boolean = false) {
        require(!manifest.usesLan) { "PERMISSION_DENIED" }
        val allowed = if (allowMediaSuffix) {
            PluginPublicDns.matches(url.host, manifest.networkDomains, manifest.mediaDomainSuffixes)
        } else {
            url.host in manifest.networkDomains
        }
        require(url.scheme == "https" && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
            allowed && url.toString().length <= 4096) { "PERMISSION_DENIED" }
    }

    fun authorizeMediaUrl(url: String) = authorize(url.toHttpUrl(), allowMediaSuffix = true)

    /** Stream remains owned by this broker until closed; callers never receive a shared client. */
    internal fun openMedia(url: String, headers: Map<String, String> = emptyMap(), activeCredential: Boolean = false): java.io.InputStream {
        return openMediaResponse(url, headers, activeCredential, progressiveDownload = false).stream
    }

    internal data class MediaResponse(val status: Int, val headers: okhttp3.Headers, val length: Long,
        val stream: java.io.InputStream) : Closeable {
        override fun close() = stream.close()
    }

    internal fun openMediaResponse(url: String, headers: Map<String, String> = emptyMap(), activeCredential: Boolean = false,
        rangeOffset: Long? = null, ifRange: String? = null, progressiveDownload: Boolean = true): MediaResponse {
        PluginMediaFormats.check(url)
        val destination = url.toHttpUrl()
        authorize(destination, allowMediaSuffix = !activeCredential)
        require(headers.size <= 32)
        val builder = Request.Builder().url(destination)
        headers.forEach { (name, value) ->
            require(name.lowercase(Locale.ROOT) !in forbiddenHeaders && value.length <= 4096)
            builder.header(name, value)
        }
        if (progressiveDownload) builder.removeHeader("Range").removeHeader("If-Range").header("Accept-Encoding", "identity")
        if (rangeOffset != null) {
            require(rangeOffset > 0 && ifRange != null)
            builder.header("Range", "bytes=$rangeOffset-").header("If-Range", ifRange)
        }
        if (activeCredential) {
            val (name, value) = credentialHeader(destination)
            require(headers.keys.none { it.equals(name, true) }) { "PERMISSION_DENIED" }
            builder.header(name, value)
        }
        checkCurrent()
        val call = client.newBuilder().callTimeout(0, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
            .build().newCall(builder.build())
        calls.add(call)
        var response: okhttp3.Response? = null
        try {
            checkCurrent()
            val opened = call.execute().also { response = it }
            if (opened.code !in setOf(200, 206)) throw PluginMediaHttpException(opened.code)
            require(!PluginMediaFormats.unsupportedMime(opened.header("Content-Type").orEmpty())) { "UNSUPPORTED_MEDIA_FORMAT" }
            val body = requireNotNull(opened.body)
            require(body.contentLength() <= MAX_MEDIA_BYTES) { "plugin media exceeds quota" }
            checkCurrent()
            val stream = object : java.io.FilterInputStream(body.byteStream()) {
                private var transferred = 0L
                private var released = false
                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    check(!released) { "stream closed" }
                    try {
                        checkCurrent()
                        val count = `in`.read(buffer, offset, length)
                        checkCurrent()
                        if (count > 0) {
                            transferred += count
                            require(transferred <= MAX_MEDIA_BYTES) { "plugin media exceeds quota" }
                        }
                        return count
                    } catch (failure: Throwable) {
                        try { close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
                        throw failure
                    }
                }
                override fun skip(count: Long): Long {
                    val buffer = ByteArray(8192)
                    var remaining = count.coerceAtLeast(0)
                    while (remaining > 0) {
                        val read = read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        if (read < 0) break
                        remaining -= read
                    }
                    return count.coerceAtLeast(0) - remaining
                }
                override fun close() {
                    if (!released) {
                        released = true
                        call.cancel()
                        try { opened.close() } finally { calls.remove(call) }
                    }
                }
            }
            return MediaResponse(opened.code, opened.headers, body.contentLength(), stream)
        } catch (failure: Throwable) {
            call.cancel()
            response?.close()
            calls.remove(call)
            throw failure
        }
    }

    private fun credentialHeader(url: HttpUrl, cryptoContext: PluginBrokerCrypto.Context? = null,
        vars: Map<String, String> = emptyMap()): Pair<String, String> {
        checkCurrent()
        val auth = manifest.authentication ?: error("PERMISSION_DENIED")
        require(auth.type in setOf("apiToken", "oauth2Pkce", "session") && url.host in auth.domains) { "PERMISSION_DENIED" }
        val lease = credential ?: error("LOGIN_REQUIRED")
        require(lease.policy == auth) { "AUTH_EXPIRED" }
        val expiresAt = lease.expiresAt
        check(expiresAt == null || expiresAt > System.currentTimeMillis()) { "AUTH_EXPIRED" }
        if (auth.type == "session") {
            auth.cookieHeader?.let { template ->
                val fieldResolved = template.replace(Regex("\\{\\{([A-Za-z0-9_.-]{1,64})\\}\\}")) { match ->
                    lease.fields[match.groupValues[1]] ?: ""
                }
                val context = cryptoContext ?: PluginBrokerCrypto.Context(
                    nowMillis = System.currentTimeMillis(),
                    authFields = lease.fields,
                    jarCookies = null,
                    authAllowed = true,
                    jarAllowed = false,
                )
                val finalCookie = PluginBrokerCrypto.resolve(fieldResolved, context, vars).first
                    .split(';')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.endsWith("=") }
                    .joinToString("; ")
                require(finalCookie.none { it in "\r\n" }) { "invalid cookie header" }
                return "Cookie" to finalCookie
            }
            val firstField = auth.fields.firstOrNull()?.let { lease.fields[it] } ?: error("AUTH_EXPIRED")
            return auth.header to (auth.prefix + firstField)
        }
        if (auth.header.equals("Cookie", ignoreCase = true)) {
            require(lease.token.none { it in ";,\\\"" }) { "invalid cookie token" }
        }
        return auth.header to (auth.prefix + lease.token)
    }

    /** No credentials, cookies or redirects, including redirects within the declared domain set. */
    internal fun imageBytes(url: String): ByteArray {
        val destination = url.toHttpUrl()
        authorize(destination)
        checkCurrent()
        val call = client.newCall(Request.Builder().url(destination).build())
        calls.add(call)
        try {
            checkCurrent()
            return call.execute().use { response ->
                require(response.code == 200 && response.header("Content-Type")?.substringBefore(';')?.lowercase(Locale.ROOT) in
                    setOf("image/png", "image/jpeg", "image/webp")) { "unsupported artwork response" }
                bounded(requireNotNull(response.body), 2 * 1024 * 1024)
            }
        } finally { calls.remove(call) }
    }

    private fun bounded(body: okhttp3.ResponseBody, limit: Int): ByteArray {
        require(body.contentLength() <= limit) { "response body too large" }
        val output = java.io.ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                checkCurrent()
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= limit) { "response body too large" }
                output.write(buffer, 0, count)
            }
        }
        checkCurrent()
        return output.toByteArray()
    }

    /** Host-only OAuth exchange. No token body or form fields are returned to plugin JavaScript. */
    internal fun tokenRequest(url: String, fields: Map<String, String>): JSONObject {
        val destination = url.toHttpUrl()
        authorize(destination)
        checkCurrent()
        require(destination.toString() == manifest.authentication?.oauth?.tokenEndpoint) { "invalid token endpoint" }
        val body = okhttp3.FormBody.Builder().apply { fields.forEach { (name, value) -> add(name, value) } }.build()
        val call = client.newCall(Request.Builder().url(destination).post(body).build())
        calls.add(call)
        try {
            checkCurrent()
            return call.execute().use { response ->
                check(response.code == 200) { "OAuth token exchange failed" }
                val raw = bounded(requireNotNull(response.body), 16 * 1024).toString(Charsets.UTF_8)
                PluginJson.check(raw, 16 * 1024)
                JSONObject(raw).also { checkCurrent() }
            }
        } finally { calls.remove(call) }
    }

    private fun checkCurrent() { check(!closed && accountCurrent() && (credential == null || credential.isCurrent())) { "CANCELLED" } }
    override fun close() {
        closed = true
        calls.forEach(Call::cancel)
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    private companion object {
        const val MAX_REQUESTS = 16
        const val MAX_MEDIA_BYTES = 512L * 1024 * 1024
        val allowedContentTypes = setOf("application/json", "application/x-www-form-urlencoded", "text/plain")
        val forbiddenHeaders = setOf("host", "connection", "content-length", "transfer-encoding", "proxy-authorization", "proxy-connection", "upgrade")

        fun responseLimit(input: JSONObject): Int {
            if (!input.has("maxResponseBytes")) return 64 * 1024
            val bytes = input.get("maxResponseBytes")
            require(bytes is Int && bytes in 1..96 * 1024) { "invalid HTTP response limit" }
            return bytes
        }
    }
}
