package melox.plugin

import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.*

class PluginBrokerCryptoTest {
    private val context = PluginBrokerCrypto.Context(
        nowMillis = 1_700_000_000_000L,
        authFields = mapOf("secret" to "hello"),
        jarCookies = mapOf("qrsig" to "xyz"),
        authAllowed = true,
        jarAllowed = true,
    )

    @Test fun computesHashesDjb2AndAesInsideTheHost() {
        val bindings = JSONArray()
            .put(JSONObject().put("name", "ts").put("op", "concat").put("parts", JSONArray().put("{{now.epochSeconds}}")))
            .put(JSONObject().put("name", "md5").put("op", "md5_hex").put("input", "{{auth.secret}}"))
            .put(JSONObject().put("name", "sha1").put("op", "sha1_hex").put("input", "{{var.ts}} {{auth.secret}}"))
            .put(JSONObject().put("name", "gtk").put("op", "djb2_hash33").put("input", "abc"))
            .put(JSONObject().put("name", "aes").put("op", "aes_128_ecb_hex_upper")
                .put("key", "e82ckenh8dichen8").put("input", "{{auth.secret}}"))
        val vars = PluginBrokerCrypto.evaluateBindings(bindings, context)
        assertEquals("1700000000", vars["ts"])
        assertEquals("5d41402abc4b2a76b9719d911017c592", vars["md5"])
        assertEquals(40, vars["sha1"]?.length)
        assertEquals("193485963", vars["gtk"])
        assertEquals(32, vars["aes"]?.length)
    }

    @Test fun authAndJarTemplatesRequireTheirExplicitScopes() {
        assertEquals("hello", PluginBrokerCrypto.resolve("{{auth.secret}}", context, emptyMap()).first)
        val denied = context.copy(authAllowed = false)
        assertFailsWith<IllegalArgumentException> {
            PluginBrokerCrypto.resolve("{{auth.secret}}", denied, emptyMap())
        }
        assertFailsWith<IllegalArgumentException> {
            PluginBrokerCrypto.resolve("{{jar.qrsig}}", context.copy(jarAllowed = false), emptyMap())
        }
        assertFailsWith<IllegalStateException> {
            PluginBrokerCrypto.resolve("{{auth.missing}}", context, emptyMap())
        }
        assertEquals("xyz", PluginBrokerCrypto.resolve("{{jar.qrsig}}", context, emptyMap()).first)
    }

    @Test fun encodesComponentsAndBoundsBindingOutput() {
        val vars = PluginBrokerCrypto.evaluateBindings(JSONArray()
            .put(JSONObject().put("name", "encoded").put("op", "url_encode").put("input", "a b&c"))
            .put(JSONObject().put("name", "escaped").put("op", "json_escape").put("input", "a\"b")), context)
        assertEquals("a%20b%26c", vars["encoded"])
        assertEquals("a\\\"b", vars["escaped"])
        assertFails {
            PluginBrokerCrypto.evaluateBindings(JSONArray().put(JSONObject().put("name", "x").put("op", "md5_hex")
                .put("input", "{{var.missing}}")), context)
        }
    }
}
