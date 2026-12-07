package melox.plugin

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.json.JSONArray

/** Validates the candidate through its isolated runtime before exposing it to PluginManager. */
internal class PluginProcessProviderFactory(
    private val accountVault: ((PluginArchiveReader.Package) -> PluginAccountVault)? = null,
    private val createRuntime: (PluginArchiveReader.Package, () -> Boolean) -> PluginProcessRuntime,
) : PluginManager.ProviderFactory {
    override fun prepare(plugin: PluginArchiveReader.Package): PluginManager.LoadedProvider {
        val refreshRequested = AtomicBoolean()
        val runtime = createRuntime(plugin) { refreshRequested.getAndSet(false) }
        try {
            val declared = JSONArray(runBlocking { runtime.invoke("__validate", JSONArray()) })
            require(declared.length() <= 64) { "INVALID_PLUGIN" }
            val methods = (0 until declared.length()).mapTo(mutableSetOf()) { index ->
                require(declared.opt(index) is String) { "INVALID_PLUGIN" }
                declared.getString(index)
            }
            require(plugin.manifest.capabilities.all { capability -> methods.containsAll(capability.methods) }) { "INVALID_PLUGIN" }
            val provider = PluginMusicProvider(plugin.manifest, PluginInvoker(runtime::invoke))
            provider.uiActionInvoker = runtime::invokeWithResult
            provider.audioInvoker = runtime::invokeWithResult
            provider.localPlaybackFile = runtime::localPlaybackFile
            provider.authorizationRefresh = { refreshRequested.set(true) }
            accountVault?.invoke(plugin)?.let { vault ->
                val source = plugin.manifest.sourceId.value
                provider.downloadAccountScope = {
                    PluginPackageTrust.sha256("$source\n${vault.selected().orEmpty()}".toByteArray(Charsets.UTF_8))
                }
                provider.downloadResumeScope = {
                    PluginPackageTrust.sha256("$source\n${plugin.archiveSha256}\n${vault.sessionStamp().orEmpty()}".toByteArray(Charsets.UTF_8))
                }
            }
            return PluginManager.LoadedProvider(provider, runtime)
        } catch (failure: Throwable) {
            runtime.close()
            throw failure
        }
    }
}
