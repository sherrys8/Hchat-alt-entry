package h.Hchat.hooks.core

import android.content.SharedPreferences
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog

abstract class LiveHookFeature(private val prefsName: String, private val key: String) : BaseFeature() {
    private var prefs: SharedPreferences? = null
    private var generation = -1L
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
        if (changed == null || changed == key) refresh()
    }

    protected abstract fun enabled(context: FeatureContext): Boolean
    protected abstract fun installHooks(context: FeatureContext): Boolean
    protected open fun onHooksDisabled(context: FeatureContext) {}

    @Synchronized
    final override fun onFeatureInstall(context: FeatureContext) {
        generation = HookRegistry.get().installationGeneration()
        prefs = HchatStorage.preferences(context.hostContext(), prefsName).also {
            it.registerOnSharedPreferenceChangeListener(listener)
        }
        refresh()
    }

    @Synchronized
    private fun refresh() {
        val current = context() ?: return
        val registry = HookRegistry.get()
        val id = featureId()
        if (prefs == null || !registry.isInstallationGenerationActive(generation)) return
        try {
            registry.withInstallationGeneration(generation) {
                val installed = enabled(current) && registry.withOwner(id) { installHooks(current) }
                if (!installed) {
                    onHooksDisabled(current)
                    registry.unhookOwner(id)
                }
            }
        } catch (error: Throwable) {
            if (!registry.isInstallationGenerationActive(generation)) return
            onHooksDisabled(current)
            registry.unhookOwner(id)
            HLog.e("[Hchat:Live] $id 切换失败", error)
        }
    }

    @Synchronized
    final override fun onFeatureDestroy(context: FeatureContext) {
        val registered = prefs
        prefs = null
        try {
            registered?.unregisterOnSharedPreferenceChangeListener(listener)
        } finally {
            onHooksDisabled(context)
            val registry = HookRegistry.get()
            if (registry.isInstallationGenerationActive(generation)) registry.unhookOwner(featureId())
        }
    }
}
