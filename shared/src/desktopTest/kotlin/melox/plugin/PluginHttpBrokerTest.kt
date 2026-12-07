package melox.plugin

import melox.music.model.SourceId
import kotlin.test.*
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject

class PluginHttpBrokerTest {
    @Test fun mediaStreamsRejectRedirectsAdaptiveFormatsAndRevokedReads(): Unit {
        for ((code, mime) in listOf(302 to "audio/mpeg", 200 to "application/dash+xml")) {
            PluginHttpBroker(manifest, internalTransport = Interceptor {
                response(it.request(), code, "bytes", "Content-Type" to mime,
                    "Location" to "https://api.example.com/next")
            }).use { broker -> assertFails { broker.openMedia("https://api.example.com/audio") } }
        }
        var current = true
        PluginHttpBroker(manifest, accountCurrent = { current }, internalTransport = Interceptor {
            response(it.request(), body = "audio-fixture", headers = arrayOf("Content-Type" to "audio/mpeg"))
        }).use { broker ->
            broker.openMedia("https://api.example.com/audio").use { stream ->
                assertEquals('a'.code, stream.read())
                current = false
                assertFailsWith<IllegalStateException> { stream.read() }
            }
        }
    }

    @Test fun mediaStreamsRejectLoginAndApiErrorBodiesWithSuccessfulStatus() {
        for (mime in listOf("Text/Html; charset=UTF-8", "application/json", "application/problem+json", "application/xml", "text/xml")) {
            PluginHttpBroker(manifest, internalTransport = Interceptor {
                response(it.request(), 200, "authentication required", "Content-Type" to mime)
            }).use { broker ->
                val failure = assertFailsWith<IllegalArgumentException> {
                    broker.openMediaResponse("https://api.example.com/audio").close()
                }
                assertEquals("UNSUPPORTED_MEDIA_FORMAT", failure.message, mime)
            }
        }
    }

    private val manifest = PluginManifest(SourceId.parse("plugin:example.http")!!, "HTTP", "1.0.0", 1,
        "index.js", emptySet(), setOf("api.example.com"))

    @Test fun rejectsCoercedModelsAndUnauthorizedOriginsBeforeNetwork() {
        PluginHttpBroker(manifest).use { broker ->
            for (raw in listOf("""{"url":123}""", """{"url":"https://api.example.com","method":123}""",
                """{"url":"https://api.example.com","headers":[]}""", """{"url":"https://api.example.com","body":{}}""",
                """{"url":"http://127.0.0.1"}""", """{"url":"https://foreign.example.com"}""",
                """{"url":"https://api.example.com:444"}""", """{"url":"https://user:password@api.example.com"}""",
                """{"url":"https://api.example.com","headers":{"Host":"private"}}""",
                """{"url":"https://api.example.com","credential":"other"}""")) {
                assertFailsWith<IllegalArgumentException>(raw) { broker.request(raw) }
            }
            broker.authorizeMediaUrl("https://api.example.com/audio.mp3")
            assertFails { broker.imageBytes("https://foreign.example.com/image.png") }
        }
    }

    @Test fun closedOrRevokedInvocationCannotStartRequests() {
        val closed = PluginHttpBroker(manifest)
        closed.close()
        assertFailsWith<IllegalStateException> { closed.request("""{"url":"https://api.example.com"}""") }
        assertFailsWith<IllegalStateException> { closed.imageBytes("https://api.example.com/image.png") }
        PluginHttpBroker(manifest, accountCurrent = { false }).use { revoked ->
            assertFailsWith<IllegalStateException> { revoked.request("""{"url":"https://api.example.com"}""") }
            assertFailsWith<IllegalStateException> { revoked.imageBytes("https://api.example.com/image.png") }
        }
    }

    private fun response(request: Request, code: Int = 200, body: String = "ok", vararg headers: Pair<String, String>) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .body(body.toResponseBody()).apply { headers.forEach { (name, value) -> header(name, value) } }.build()

    @Test fun nasRequestsUseOnlyTheAuthorizedOriginAndHostManagedCredential() {
        val origin = PluginLanAccess.parse("http://192.168.1.10:5666")
        val nas = manifest.copy(networkDomains = emptySet(), authentication = null, lanTokenHeader = "X-NAS-Token")
        val lan = PluginLanAccess(origin, "X-NAS-Token", "fixture-token")
        assertEquals(listOf("192.168.1.10"), lan.dns.lookup(origin.host).map { it.hostAddress })
        for (invalid in listOf("http://example.com", "http://10.0.0.1/path", "http://127.0.0.1", "http://192.168.001.10")) {
            assertFailsWith<IllegalArgumentException> { PluginLanAccess.parse(invalid) }
        }
        val requests = mutableListOf<Request>()
        val transport = Interceptor { chain ->
            val request = chain.request().also(requests::add)
            if (request.url.encodedPath == "/redirect") response(request, 302, "", "Location" to "${origin}login")
            else response(request)
        }
        PluginHttpBroker(nas, internalTransport = transport).use { broker ->
            assertFailsWith<IllegalArgumentException> { broker.request("""{"url":"${origin}login"}""") }
        }
        PluginHttpBroker(nas, internalTransport = transport, lan = lan).use { broker ->
            broker.request("""{"url":"${origin}login"}""")
            assertNull(requests.single().header("X-NAS-Token"))
            broker.request("""{"url":"${origin}item","method":"DELETE","credential":"active"}""")
            assertEquals("fixture-token", requests.last().header("X-NAS-Token"))
            assertEquals("DELETE", requests.last().method)
            for (url in listOf("https://192.168.1.10:5666/path", "http://192.168.1.11:5666/path", "http://192.168.1.10/path")) {
                assertFailsWith<IllegalArgumentException> { broker.request("""{"url":"$url","credential":"active"}""") }
            }
            assertFailsWith<IllegalArgumentException> {
                broker.request("""{"url":"${origin}login","headers":{"x-nas-token":"override"}}""")
            }
            assertFailsWith<IllegalArgumentException> { broker.authorizeMediaUrl("${origin}audio.mp3") }
            assertFailsWith<IllegalArgumentException> { broker.request("""{"url":"${origin}redirect","credential":"active"}""") }
            assertEquals(listOf("/login", "/item", "/redirect"), requests.map { it.url.encodedPath })
        }
    }

    @Test fun loginJarStaysOnAuthorizedHostsAndDoesNotExposeSetCookie() {
        val loginHost = "login.example.com"
        val auth = PluginAuthentication("session", domains = manifest.networkDomains, loginDomains = setOf(loginHost), fields = listOf("sid"))
        val allowed = manifest.copy(authentication = auth, networkDomains = manifest.networkDomains + setOf(loginHost, "public.example.com"))
        var now = System.currentTimeMillis()
        val jar = PluginLoginJar { now }
        val sent = mutableListOf<Request>()
        PluginHttpBroker(allowed, internalTransport = Interceptor { chain ->
            val request = chain.request().also(sent::add)
            when (request.url.encodedPath) {
                "/start" -> response(request, 302, "", "Set-Cookie" to "sid=fixture; Path=/login; Secure; HttpOnly",
                    "Location" to "https://$loginHost/login/step")
                "/login/step" -> response(request, 302, "", "Location" to "https://public.example.com/")
                else -> response(request)
            }
        }).use { broker ->
            val request = """{"url":"https://$loginHost/start","jar":"login"}"""
            assertFailsWith<IllegalArgumentException> { broker.request(request) }
            val result = JSONObject(broker.request(request, jar))
            assertEquals(302, result.getInt("status"))
            assertEquals(2, sent.size)
            assertNull(sent.first().header("Cookie"))
            assertEquals("sid=fixture", sent.last().header("Cookie"))
            assertFalse(result.getJSONObject("headers").keys().asSequence().any { it.equals("Set-Cookie", ignoreCase = true) })
            assertEquals("fixture", jar.valueForCommit("sid"))
            broker.request("""{"url":"https://api.example.com/login/next","jar":"login"}""", jar)
            assertNull(sent.last().header("Cookie"))
            broker.request("""{"url":"https://$loginHost/outside","jar":"login"}""", jar)
            assertNull(sent.last().header("Cookie"))
            broker.request("""{"url":"https://$loginHost/login/finish","jar":"login","headers":{"X-Test":"{{jar.sid}}"}}""", jar)
            assertEquals("fixture", sent.last().header("X-Test"))
            now += 10 * 60_000L
            assertNull(jar.valueForCommit("sid"))
            assertFailsWith<IllegalArgumentException> { broker.request("""{"url":"https://public.example.com/","jar":"login"}""", jar) }
            assertFailsWith<IllegalArgumentException> {
                broker.request("""{"url":"https://$loginHost/","jar":"login","credential":"active"}""", jar)
            }
            assertEquals(5, sent.size)
        }
    }

    @Test fun redirectsAuthorizeEachOriginDropHeadersAndConvertPostToGet() {
        val requests = mutableListOf<Request>()
        val transport = Interceptor { chain ->
            val request = chain.request().also(requests::add)
            if (requests.size == 1) response(request, 302, "", "Location" to "https://cdn.example.com/next")
            else response(request, 200, "result", "Set-Cookie" to "session=private", "X-Result" to "value")
        }
        PluginHttpBroker(manifest.copy(networkDomains = manifest.networkDomains + "cdn.example.com"), internalTransport = transport).use {
            val result = JSONObject(it.request("""{"url":"https://api.example.com/start","method":"POST","body":"payload","headers":{"Authorization":"script-value","X-Custom":"test"}}"""))
            assertEquals("POST", requests[0].method)
            assertEquals("GET", requests[1].method)
            assertNull(requests[1].header("Authorization"))
            assertNull(requests[1].header("X-Custom"))
            assertEquals("result", result.getString("body"))
            assertEquals(200, result.getInt("status"))
            assertFalse(result.getJSONObject("headers").has("Set-Cookie"))
        }
        var calls = 0
        PluginHttpBroker(manifest, internalTransport = Interceptor { chain ->
            calls++; response(chain.request(), 307, "", "Location" to "https://foreign.example.com/")
        }).use {
            assertFails { it.request("""{"url":"https://api.example.com"}""") }
            assertEquals(1, calls)
        }
    }

    @Test fun quotasOversizedBodiesAndRevocationDiscardResponses(): Unit {
        var calls = 0
        PluginHttpBroker(manifest, internalTransport = Interceptor { chain -> calls++; response(chain.request()) }).use { broker ->
            repeat(16) { broker.request("""{"url":"https://api.example.com"}""") }
            assertFails { broker.request("""{"url":"https://api.example.com"}""") }
            assertEquals(16, calls)
        }
        PluginHttpBroker(manifest, internalTransport = Interceptor { response(it.request(), body = "x".repeat(96 * 1024 + 1)) }).use { broker ->
            assertFails { broker.request("""{"url":"https://api.example.com"}""") }
        }
        var current = true
        PluginHttpBroker(manifest, accountCurrent = { current }, internalTransport = Interceptor {
            current = false; response(it.request())
        }).use { broker -> assertFailsWith<IllegalStateException> { broker.request("""{"url":"https://api.example.com"}""") } }
    }

    @Test fun artworkRejectsRedirectsFormatsAndOversizedResponses(): Unit {
        for ((status, mime, body) in listOf(Triple(302, "image/png", ""), Triple(200, "text/html", "html"),
            Triple(200, "image/png", "x".repeat(2 * 1024 * 1024 + 1)))) {
            PluginHttpBroker(manifest, internalTransport = Interceptor {
                response(it.request(), status, body, "Content-Type" to mime, "Location" to "https://api.example.com/next")
            }).use { broker -> assertFails { broker.imageBytes("https://api.example.com/image") } }
        }
        PluginHttpBroker(manifest, internalTransport = Interceptor {
            response(it.request(), 200, "encoded-image", "Content-Type" to "image/png; charset=binary")
        }).use { broker -> assertEquals("encoded-image", broker.imageBytes("https://api.example.com/image").toString(Charsets.UTF_8)) }
    }

    @Test fun credentialInjectionRequiresMatchingSourcePolicySessionAndDestination(): Unit {
        val auth = PluginAuthentication("apiToken", domains = setOf("api.example.com"))
        val secured = manifest.copy(authentication = auth, networkDomains = manifest.networkDomains + "public.example.com")
        val root = java.nio.file.Files.createTempDirectory("broker-vault").toFile()
        try {
            val protection = object : melox.platform.SecretProtection {
                override fun protect(plain: ByteArray) = plain.reversedArray()
                override fun unprotect(encrypted: ByteArray) = encrypted.reversedArray()
            }
            val vault = PluginAccountVault(manifest.sourceId, root, protection)
            vault.importTokenAndActivate("Fixture", "host-only-token", auth)
            val lease = assertNotNull(vault.lease())
            var calls = 0
            val transport = Interceptor {
                calls++
                assertEquals("Bearer host-only-token", it.request().header("Authorization"))
                response(it.request())
            }
            PluginHttpBroker(secured, internalTransport = transport, credential = lease).use { broker ->
                broker.request("""{"url":"https://api.example.com","credential":"active","headers":{"Authorization":"script-value"}}""")
                assertFails { broker.request("""{"url":"https://public.example.com","credential":"active"}""") }
                assertEquals(1, calls)
                vault.activate(null)
                assertFails { broker.request("""{"url":"https://api.example.com","credential":"active"}""") }
                assertEquals(1, calls)
            }
            vault.activate(vault.accounts().single().id)
            val selected = assertNotNull(vault.lease())
            assertFails { PluginHttpBroker(secured.copy(sourceId = SourceId.parse("plugin:example.foreign")!!), credential = selected) }
            PluginHttpBroker(secured.copy(authentication = auth.copy(prefix = "Changed ")), internalTransport = transport, credential = selected).use {
                assertFails { it.request("""{"url":"https://api.example.com","credential":"active"}""") }
            }
            PluginHttpBroker(secured, internalTransport = transport).use {
                assertFailsWith<IllegalStateException> { it.request("""{"url":"https://api.example.com","credential":"active"}""") }
            }
            assertEquals(1, calls)
        } finally { root.deleteRecursively() }
    }

    @Test fun mediaSuffixesAllowAnonymousStreamsButNeverApiRequests() {
        val suffixed = manifest.copy(mediaDomainSuffixes = setOf("cdn.example.com"))
        PluginHttpBroker(suffixed, internalTransport = Interceptor {
            response(it.request(), body = "audio", headers = arrayOf("Content-Type" to "audio/mpeg"))
        }).use { broker ->
            broker.authorizeMediaUrl("https://edge1.cdn.example.com/song.mp3")
            broker.openMedia("https://edge1.cdn.example.com/song.mp3").use {
                assertEquals("audio", it.readBytes().toString(Charsets.UTF_8))
            }
            assertFailsWith<IllegalArgumentException> {
                broker.request("""{"url":"https://edge1.cdn.example.com/api"}""")
            }
            assertFails { broker.imageBytes("https://edge1.cdn.example.com/cover.png") }
        }
    }

    @Test fun sessionCredentialsSignedRequestsAndAccountWritesStayHostSide() {
        val auth = PluginAuthentication("session", header = "Cookie", prefix = "", domains = setOf("api.example.com"),
            fields = listOf("token", "uid"), cookieHeader = "token={{token}}; uid={{uid}}")
        val secured = manifest.copy(authentication = auth)
        val lease = object : PluginCredentialLease {
            override val source = secured.sourceId
            override val token = "session"
            override val policy = auth
            override val expiresAt: Long? = null
            override val fields = mapOf("token" to "tok", "uid" to "42")
            override fun isCurrent() = true
        }
        val requests = mutableListOf<Request>()
        val transport = Interceptor { chain ->
            requests += chain.request()
            response(chain.request(), body = "ok", headers = arrayOf("Content-Type" to "text/plain"))
        }
        PluginHttpBroker(secured, credential = lease, internalTransport = transport).use { broker ->
            val result = JSONObject(broker.request("""{
                "url":"https://api.example.com/v1/{{var.path}}?ts={{now.epochSeconds}}",
                "credential":"active","method":"PUT",
                "headers":{"Content-Type":"application/json"},
                "body":"{\"sig\":\"{{var.sig}}\",\"token\":\"{{auth.token}}\"}",
                "bindings":[
                    {"name":"path","op":"md5_hex","input":"{{auth.uid}}"},
                    {"name":"sig","op":"sha256_hex","input":"{{auth.token}}"}
                ],
                "responseEncoding":"base64"
            }"""))
            assertEquals("ok", String(java.util.Base64.getDecoder().decode(result.getString("body"))))
            assertEquals(1, requests.size)
            val put = requests.single()
            assertEquals("PUT", put.method)
            assertEquals("token=tok; uid=42", put.header("Cookie"))
            assertEquals("a1d0c6e83f027327d8461063f4ac58a6", put.url.pathSegments.last())
            assertEquals(10, put.url.queryParameter("ts")?.length)
            val sent = put.body?.let { body ->
                okio.Buffer().also { body.writeTo(it) }.readUtf8()
            }.orEmpty()
            assertTrue(sent.contains("\"token\":\"tok\""))
            assertTrue(sent.contains("\"sig\":\"") && sent.length > 40)

            broker.request("""{"url":"https://api.example.com/item","credential":"active","method":"DELETE"}""")
            assertEquals("DELETE", requests.last().method)
            assertNull(requests.last().body)
            assertFails { broker.request("""{"url":"https://api.example.com/item","credential":"active","method":"PATCH"}""") }
            assertFails { broker.request("""{"url":"https://api.example.com/item","method":"PUT"}""") }
        }
    }

    @Test fun rejectsUnsupportedContentTypeJarAndEncoding() {
        PluginHttpBroker(manifest, internalTransport = Interceptor { response(it.request()) }).use { broker ->
            assertFailsWith<IllegalArgumentException> {
                broker.request("""{"url":"https://api.example.com/","method":"POST","headers":{"Content-Type":"multipart/form-data"},"body":"x"}""")
            }
            assertFailsWith<IllegalArgumentException> {
                broker.request("""{"url":"https://api.example.com/","jar":"login"}""")
            }
            assertFailsWith<IllegalArgumentException> {
                broker.request("""{"url":"https://api.example.com/","responseEncoding":"hex"}""")
            }
            assertFails {
                broker.request("""{"url":"https://api.example.com/","bindings":[{"name":"x","op":"unknown"}]}""")
            }
        }
    }
}
