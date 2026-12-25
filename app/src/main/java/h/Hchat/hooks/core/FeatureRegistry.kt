package h.Hchat.hooks.core

import h.Hchat.hooks.api.core.WechatApiFeature
import h.Hchat.hooks.items.payment.core.AutoRedPacketFeature
import h.Hchat.hooks.items.payment.transfer.AutoTransferFeature
import h.Hchat.hooks.items.protobuf.ProtobufPacketFeature
import h.Hchat.hooks.items.script.ScriptPluginFeature
import h.Hchat.hooks.items.settings.SettingsFeature

/**
 * 精简后的功能注册表，仅保留红包、转账、Protobuf 抓包与脚本插件。
 *
 * 入口与公共 API 不属于用户功能：
 * - SettingsFeature：提供微信内的 Hchat 设置入口
 * - WechatApiFeature：为红包、转账、Protobuf 与脚本插件提供公共 API 基础设施
 */
object FeatureRegistry {
    @JvmStatic
    fun createDefaultManager(): FeatureManager {
        return FeatureManager()
            .register(SettingsFeature())
            .register(WechatApiFeature())
            .register(AutoRedPacketFeature())
            .register(AutoTransferFeature())
            .register(ProtobufPacketFeature())
            .register(ScriptPluginFeature())
    }
}
