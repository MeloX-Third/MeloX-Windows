package melox.plugin

import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure substitution and cryptographic helpers for [PluginHttpBroker]. Secrets stay in the
 * host process; plugin JavaScript only ever names them through host-evaluated templates.
 */
internal object PluginBrokerCrypto {
    private val placeholderRegex = Regex("\\{\\{(now|auth|jar|var)\\.([A-Za-z0-9_.-]{1,64})\\}\\}")
    private const val MAX_BINDINGS = 16
    private const val MAX_OUTPUT_BYTES = 32 * 1024

    data class Context(
        val nowMillis: Long,
        val authFields: Map<String, String>?,
        val jarCookies: Map<String, String>?,
        val authAllowed: Boolean,
        val jarAllowed: Boolean,
    )

    fun evaluateBindings(rawBindings: JSONArray?, ctx: Context): Map<String, String> {
        if (rawBindings == null || rawBindings.length() == 0) return emptyMap()
        require(rawBindings.length() <= MAX_BINDINGS) { "too many request bindings" }
        val vars = linkedMapOf<String, String>()
        for (index in 0 until rawBindings.length()) {
            val item = rawBindings.getJSONObject(index)
            val name = item.opt("name") as? String ?: error("binding name must be a string")
            require(name.matches(Regex("[A-Za-z0-9_.-]{1,64}"))) { "invalid binding name" }
            require(name !in vars) { "duplicate binding name" }
            val op = item.opt("op") as? String ?: error("binding op must be a string")
            val evaluated = when (op) {
                "concat" -> {
                    val parts = item.getJSONArray("parts")
                    require(parts.length() in 1..32) { "invalid concat parts" }
                    buildString {
                        for (partIndex in 0 until parts.length()) {
                            val raw = parts.opt(partIndex) as? String ?: error("concat part must be a string")
                            append(resolve(raw, ctx, vars).first)
                        }
                    }
                }
                "md5_hex" -> digestHex("MD5", resolveInput(item, ctx, vars), uppercase = false)
                "md5_hex_upper" -> digestHex("MD5", resolveInput(item, ctx, vars), uppercase = true)
                "sha1_hex" -> digestHex("SHA-1", resolveInput(item, ctx, vars), uppercase = false)
                "sha256_hex" -> digestHex("SHA-256", resolveInput(item, ctx, vars), uppercase = false)
                "djb2_hash33" -> {
                    val seed = if (item.has("seed")) {
                        val raw = item.opt("seed")
                        require(raw is Number && raw.toDouble().isFinite() && raw.toDouble() == kotlin.math.floor(raw.toDouble())) {
                            "invalid djb2 seed"
                        }
                        raw.toLong()
                    } else 5381L
                    var hash = seed
                    resolveInput(item, ctx, vars).toByteArray(Charsets.UTF_8).forEach { byte ->
                        hash += (hash shl 5) + (byte.toInt() and 0xff)
                    }
                    (hash and 0x7fffffffL).toString()
                }
                "aes_128_ecb_hex_upper" -> {
                    val keyRaw = item.opt("key") as? String ?: error("missing AES key")
                    val keyBytes = resolve(keyRaw, ctx, vars).first.toByteArray(Charsets.UTF_8)
                    require(keyBytes.size == 16) { "AES-128 key must be 16 bytes" }
                    val plain = resolveInput(item, ctx, vars).toByteArray(Charsets.UTF_8)
                    val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
                    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
                    cipher.doFinal(plain).joinToString("") { "%02X".format(it.toInt() and 0xff) }
                }
                "url_encode" -> URLEncoder.encode(resolveInput(item, ctx, vars), Charsets.UTF_8.name())
                    .replace("+", "%20")
                "json_escape" -> {
                    val quoted = JSONObject.quote(resolveInput(item, ctx, vars))
                    quoted.substring(1, quoted.length - 1)
                }
                else -> error("unsupported binding operation")
            }
            require(evaluated.toByteArray(Charsets.UTF_8).size <= MAX_OUTPUT_BYTES) { "binding result too large" }
            vars[name] = evaluated
        }
        return vars
    }

    fun resolve(template: String, ctx: Context, vars: Map<String, String>): Pair<String, Boolean> {
        var usedSecret = false
        var replacements = 0
        val out = placeholderRegex.replace(template) { match ->
            require(++replacements <= 64) { "too many template substitutions" }
            val scope = match.groupValues[1]
            val key = match.groupValues[2]
            when (scope) {
                "now" -> when (key) {
                    "epochSeconds" -> (ctx.nowMillis / 1000L).toString()
                    "epochMillis" -> ctx.nowMillis.toString()
                    else -> error("unknown time variable")
                }
                "auth" -> {
                    require(ctx.authAllowed) { "PERMISSION_DENIED" }
                    val fields = ctx.authFields ?: error("LOGIN_REQUIRED")
                    val value = fields[key] ?: error("AUTH_EXPIRED")
                    usedSecret = true
                    value
                }
                "jar" -> {
                    require(ctx.jarAllowed) { "PERMISSION_DENIED" }
                    val cookies = ctx.jarCookies ?: error("LOGIN_REQUIRED")
                    usedSecret = true
                    cookies[key] ?: ""
                }
                "var" -> vars[key] ?: error("unknown binding variable")
                else -> error("unknown template scope")
            }
        }
        require(out.toByteArray(Charsets.UTF_8).size <= MAX_OUTPUT_BYTES) { "resolved template too large" }
        return out to usedSecret
    }

    private fun resolveInput(item: JSONObject, ctx: Context, vars: Map<String, String>): String {
        val raw = item.opt("input") as? String ?: error("binding input must be a string")
        return resolve(raw, ctx, vars).first
    }

    private fun digestHex(algorithm: String, input: String, uppercase: Boolean): String {
        val bytes = MessageDigest.getInstance(algorithm).digest(input.toByteArray(Charsets.UTF_8))
        val format = if (uppercase) "%02X" else "%02x"
        return bytes.joinToString("") { format.format(it.toInt() and 0xff) }
    }
}
