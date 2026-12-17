package h.Hchat.ui.miuix

import h.Hchat.hooks.api.core.WechatApiFeature
import h.Hchat.hooks.core.FeatureRegistry
import h.Hchat.hooks.items.payment.core.AutoRedPacketFeature
import h.Hchat.hooks.items.payment.transfer.AutoTransferFeature
import h.Hchat.hooks.items.script.ScriptPluginFeature
import h.Hchat.hooks.items.settings.SettingsFeature
import h.Hchat.hooks.items.subscribe.RemoveSubscribeAdsFeature
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdFeatureSettingsTest {
    @Test
    fun onlyPaymentAndScriptFeaturesRemainRegisteredAndGrouped() {
        val ids = FeatureRegistry.createDefaultManager().features().map { it.featureId() }.toSet()
        assertEquals(
            setOf(
                SettingsFeature.ID,
                WechatApiFeature.ID,
                AutoRedPacketFeature.ID,
                AutoTransferFeature.ID,
                ScriptPluginFeature.ID
            ),
            ids
        )

        val adProvider = object : SimpleFeatureSettingsProvider(
            RemoveSubscribeAdsFeature.ID, "", "", FeatureSettingsProvider.CATEGORY_PRACTICAL
        ) {}
        val redPacketProvider = object : SimpleFeatureSettingsProvider(
            AutoRedPacketFeature.ID, "", "", FeatureSettingsProvider.CATEGORY_PRACTICAL
        ) {}
        val transferProvider = object : SimpleFeatureSettingsProvider(
            AutoTransferFeature.ID, "", "", FeatureSettingsProvider.CATEGORY_PRACTICAL
        ) {}
        val settingsProvider = object : SimpleFeatureSettingsProvider(
            SettingsFeature.ID, "", "", FeatureSettingsProvider.CATEGORY_PRACTICAL
        ) {}

        val groups = practicalFeatureGroups(
            listOf(adProvider, redPacketProvider, transferProvider, settingsProvider)
        )
        assertEquals(listOf("红包转账", "界面"), groups.map { it.title })
        assertEquals(
            listOf(AutoRedPacketFeature.ID, AutoTransferFeature.ID),
            groups.first { it.title == "红包转账" }.providers.map { it.featureId() }
        )
        assertFalse(groups.any { group -> group.providers.any { it.featureId() == RemoveSubscribeAdsFeature.ID } })
    }
}
