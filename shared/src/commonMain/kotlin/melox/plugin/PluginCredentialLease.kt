package melox.plugin

import melox.music.model.SourceId

/** Host-only authorization; implementations own platform storage and durable revocation checks. */
internal interface PluginCredentialLease {
    val source: SourceId
    val token: String
    val policy: PluginAuthentication
    val expiresAt: Long?
    /** Session-mode fields; empty for token/OAuth credentials. */
    val fields: Map<String, String> get() = emptyMap()
    fun isCurrent(): Boolean
}
