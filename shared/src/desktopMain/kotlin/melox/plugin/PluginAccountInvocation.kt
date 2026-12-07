package melox.plugin

import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** Capture one account selection for the entire invocation; secrets stay in the host broker. */
internal class PluginAccountInvocation(
    private val manifest: PluginManifest,
    private val vault: PluginAccountVault,
    private val storageBase: File,
    private val broker: (PluginManifest, () -> Boolean, PluginCredentialLease?) -> PluginHttpBroker = { manifest, active, lease ->
        PluginHttpBroker(manifest, accountCurrent = active, credential = lease)
    },
) {
    private val loginJar = PluginLoginJar()
    private val lan = manifest.takeIf(PluginManifest::usesLan)?.let { DesktopPluginLan(it, storageBase) }

    fun capture(method: String = "__validate", forceRefresh: Boolean = false): PluginInvocationContext {
        val selectionStamp = vault.selectionStamp()
        var stamp = vault.sessionStamp()
        val selected = vault.selected()
        // Unreadable credentials leave public methods available; explicit credential calls fail.
        var lease = runCatching { vault.lease() }.getOrNull()?.takeIf { it.policy == manifest.authentication }
        check(vault.sessionStamp() == stamp && vault.selectionStamp() == selectionStamp) { "CANCELLED" }
        val previous = lease
        if (method != "__validate" && previous?.policy?.type == "oauth2Pkce" &&
            (forceRefresh || previous.expiresAt?.let { it <= System.currentTimeMillis() + 30_000 } == true)) {
            val configuration = requireNotNull(previous.policy.oauth)
            val refresh = previous.refreshToken
            if (refresh != null) try {
                val active = { previous.isCurrent() && vault.sessionStamp() == stamp }
                val tokens = broker(manifest, active, null).use {
                    PluginOAuthContract.parseTokens(it.tokenRequest(configuration.tokenEndpoint, mapOf(
                        "grant_type" to "refresh_token", "refresh_token" to refresh, "client_id" to configuration.clientId)))
                }
                check(active()) { "CANCELLED" }
                val refreshed = vault.replaceTokens(previous, PluginAccountVault.Tokens(tokens.accessToken, tokens.refreshToken, tokens.expiresAt))
                lease = refreshed
                stamp = refreshed.selectionStamp
            } catch (failure: Exception) {
                if (failure is InterruptedException || failure is java.util.concurrent.CancellationException) throw failure
                check(vault.sessionStamp() == stamp) { "CANCELLED" }
                // Keep the account for reauthorization; expired credentials remain rejected by the broker.
            }
        }
        val account = lease?.account?.let {
            JSONObject().put("id", it.id).put("displayName", it.displayName)
                .put("accountId", it.accountId)
        }
        val lanSnapshot = lan?.takeIf { method in PluginCapability.UserInterface.methods }?.capture()
        val current = { vault.sessionStamp() == stamp && (lanSnapshot == null || lan?.current(lanSnapshot) == true) }
        val policy = manifest.authentication?.takeIf {
            it.type in setOf("apiToken", "session") && method in PluginCapability.UserInterface.methods
        }
        val pending = AtomicReference<(() -> Unit)?>(null)
        val mediaAccess = lease?.takeIf { method in setOf("resolvePlayback", "resolveDownload") }?.let { captured ->
            PluginMediaAccess({ captured.isCurrent() && current() }, { vault.selectionStamp() == selectionStamp }) { active ->
                broker(manifest, active, captured)
            }
        }
        return PluginInvocationContext(account, current, { pending.getAndSet(null) }, mediaAccess) { token, active ->
            val valid = { active() && current() }
            val transport = if (lanSnapshot == null) broker(manifest, valid, lease)
                else PluginHttpBroker(manifest, accountCurrent = valid, lan = lanSnapshot.access)
            PluginHostCalls(token, transport, PluginStorage(manifest.sourceId, selected, storageBase),
                valid, loginJar.takeIf { policy != null }, policy?.let { auth ->
                    { operation, input ->
                        check(valid()) { "CANCELLED" }
                        if (operation == "auth.clearJar") loginJar.clear() else {
                            require(method == "uiAction" && pending.get() == null) { "PERMISSION_DENIED" }
                            val change: () -> Unit = when (operation) {
                                "auth.signOut" -> ({ vault.activate(null) })
                                "auth.commitSession" -> sessionChange(input.getJSONObject("spec"), auth)
                                else -> error("UNSUPPORTED_OPERATION")
                            }
                            pending.set {
                                check(current()) { "CANCELLED" }
                                change()
                                loginJar.clear()
                            }
                        }
                        JSONObject.NULL
                    }
                }, lanSnapshot?.let { snapshot ->
                    { operation, input ->
                        check(valid()) { "CANCELLED" }
                        when (operation) {
                            "lan.origin" -> snapshot.access.origin?.toString() ?: JSONObject.NULL
                            "lan.signedIn" -> snapshot.access.credential != null
                            "lan.sha256" -> {
                                require(method == "uiAction") { "PERMISSION_DENIED" }
                                val value = input.opt("value") as? String ?: throw IllegalArgumentException("INVALID_ARGUMENT")
                                PluginPackageTrust.sha256(value.toByteArray(Charsets.UTF_8))
                            }
                            else -> {
                                require(method == "uiAction" && pending.get() == null) { "PERMISSION_DENIED" }
                                val change = requireNotNull(lan).changeSession(snapshot, input, signIn = operation == "lan.signIn")
                                pending.set(change)
                                JSONObject.NULL
                            }
                        }
                    }
                })
        }
    }

    private fun sessionChange(spec: JSONObject, policy: PluginAuthentication): () -> Unit {
        val label = (spec.opt("displayName") as? String)?.trim().orEmpty()
        require(label.isNotEmpty() && label.length <= 120) { "INVALID_ARGUMENT" }
        val id = if (spec.has("accountId")) {
            (spec.opt("accountId") as? String ?: throw IllegalArgumentException("INVALID_ARGUMENT")).trim().also {
                require(it.length <= 128 && it.none(Char::isISOControl)) { "INVALID_ARGUMENT" }
            }.takeIf(String::isNotEmpty)
        } else null
        val fields = linkedMapOf<String, String>()
        for (key in listOf("fields", "jarFields")) {
            if (!spec.has(key)) continue
            val map = spec.optJSONObject(key) ?: throw IllegalArgumentException("INVALID_ARGUMENT")
            require(map.length() <= 32) { "INVALID_ARGUMENT" }
            for (name in map.keys()) {
                require(name.matches(Regex("[A-Za-z0-9_.-]{1,64}")) &&
                    (policy.type != "session" || name in policy.fields)) { "INVALID_ARGUMENT" }
                val value = map.opt(name) as? String ?: throw IllegalArgumentException("INVALID_ARGUMENT")
                val resolved = if (key == "jarFields") loginJar.valueForCommit(value) else value
                if (resolved != null) fields[name] = resolved
            }
        }
        return if (policy.type == "apiToken") {
            val token = fields["token"] ?: fields.values.firstOrNull(String::isNotEmpty) ?: error("AUTH_EXPIRED")
            require(token.length in 1..4096 && token.all { it.code in 33..126 }) { "INVALID_ARGUMENT" }
            ({ vault.importTokenAndActivate(label, token, policy, id) })
        } else {
            check(fields.values.any(String::isNotEmpty)) { "AUTH_EXPIRED" }
            require(fields.values.all { value -> value.length <= 4096 && value.all { it.code in 32..126 && it != ';' } }) {
                "INVALID_ARGUMENT"
            }
            ({ vault.importSessionAndActivate(label, fields, policy, id) })
        }
    }
}
