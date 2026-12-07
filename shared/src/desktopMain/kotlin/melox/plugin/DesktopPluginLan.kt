package melox.plugin

import java.io.File
import java.io.FileNotFoundException
import melox.platform.DesktopSecretProtection
import okhttp3.HttpUrl
import org.json.JSONObject

internal class DesktopPluginLan(manifest: PluginManifest, base: File) {
    init { require(manifest.usesLan) }

    class Snapshot(val revision: String?, val access: PluginLanAccess)

    private val file = File(base, "melox-plugin-lan-v1/${PluginPackageTrust.sha256(manifest.sourceId.value.toByteArray())}.dpapi")
    private val source = manifest.sourceId.value
    private val header = manifest.lanTokenHeader ?: "Cookie"
    private val prefix = manifest.lanCookie?.let { "$it=" }.orEmpty()

    fun capture(): Snapshot {
        val encrypted = ciphertext()
        val record = encrypted?.let(::decode)
        val origin = record?.optString("origin")?.takeIf(String::isNotEmpty)?.let(PluginLanAccess::parse)
        val token = record?.optString("token")?.takeIf { origin != null && TOKEN.matches(it) &&
            record.optString("header") == header && record.optString("prefix") == prefix }
        return Snapshot(encrypted?.let(PluginPackageTrust::sha256), PluginLanAccess(origin, header, token?.let { prefix + it }))
    }

    fun current(snapshot: Snapshot): Boolean = ciphertext()?.let(PluginPackageTrust::sha256) == snapshot.revision

    fun save(raw: String?) {
        val origin = raw?.let(PluginLanAccess::parse)
        if (origin != capture().access.origin) write(origin, null)
    }

    fun changeSession(snapshot: Snapshot, input: JSONObject, signIn: Boolean): () -> Unit {
        val origin = checkNotNull(snapshot.access.origin) { "PERMISSION_DENIED" }
        val token = if (signIn) {
            (input.opt("value") as? String)?.takeIf(TOKEN::matches) ?: throw IllegalArgumentException("INVALID_ARGUMENT")
        } else null
        return {
            check(current(snapshot)) { "CANCELLED" }
            write(origin, token)
        }
    }

    private fun write(origin: HttpUrl?, token: String?) {
        val protector = checkNotNull(DesktopSecretProtection.current) { "PERSISTENCE_FAILED" }
        val record = JSONObject().put("source", source).put("origin", origin?.toString())
            .put("header", header).put("prefix", prefix).put("token", token)
        val plain = record.toString().toByteArray()
        try {
            val encrypted = protector.protect(plain)
            val verified = protector.unprotect(encrypted)
            try { check(plain.contentEquals(verified)) { "PERSISTENCE_FAILED" } }
            finally { verified.fill(0) }
            PluginPrivateFiles.write(file, encrypted)
        } finally { plain.fill(0) }
    }

    private fun ciphertext(): ByteArray? = try { PluginPrivateFiles.read(file, 32 * 1024) }
    catch (_: FileNotFoundException) { null }

    private fun decode(encrypted: ByteArray): JSONObject {
        val protector = checkNotNull(DesktopSecretProtection.current) { "PERSISTENCE_FAILED" }
        val plain = protector.unprotect(encrypted)
        return try {
            JSONObject(plain.toString(Charsets.UTF_8)).also { require(it.getString("source") == source) { "PERMISSION_DENIED" } }
        }
        finally { plain.fill(0) }
    }

    private companion object {
        val TOKEN = Regex("[A-Za-z0-9._~+/=%-]{1,4096}")
    }
}
