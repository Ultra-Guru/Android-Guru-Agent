package com.apex.agent.di

import com.apex.agent.core.tools.ToolRegistry
import com.apex.agent.core.tools.SafeAgentTool
import com.apex.agent.core.tools.builtin.phone.PhoneController
import com.apex.agent.core.tools.builtin.phone.PhonePort
import com.apex.agent.core.tools.builtin.phone.PhoneSafetyConfig
import com.apex.agent.core.tools.builtin.phone.PhoneScreenTool
import com.apex.agent.core.tools.builtin.phone.PhoneSession
import com.apex.agent.core.tools.builtin.phone.PhoneKeyTool
import com.apex.agent.core.tools.builtin.phone.PhoneNotificationsTool
import com.apex.agent.core.tools.builtin.phone.PhoneOpenTool
import com.apex.agent.core.tools.builtin.phone.PhoneRunTool
import com.apex.agent.core.tools.builtin.phone.PhoneStatusTool
import com.apex.agent.core.tools.builtin.phone.PhoneSwipeTool
import com.apex.agent.core.tools.builtin.phone.PhoneSystemTool
import com.apex.agent.core.tools.builtin.phone.PhoneTapTool
import com.apex.agent.core.tools.builtin.phone.PhoneTypeTool
import com.apex.agent.core.tools.builtin.phone.PhoneWaitTool
import com.apex.agent.phone.AndroidPhonePort
import com.apex.agent.ui.screen.settings.SettingsRepository

/**
 * 手机操控工具族注册（Phone* 11 个）——自 [ToolModule] 拆出（SRP 预算，
 * 与 [registerDeviceTools] 同款模式）。
 *
 * 共享一个 [PhoneSession]（跨调用的最近观察）与一个 [PhoneController]（三道
 * 门 + 动作后验证）；总开关与安全配置**实时读设置**（每次调用取 value，切
 * 设置即生效，对齐 PermissionMode / clipboardBridgeEnabled 惯例）。
 * 工具是否进请求由「已连接服务」通道决定（开关开启时
 * [AndroidConnectedServicesProvider.connectedToolIds] 并入全部 id）。
 */
internal fun registerPhoneControlTools(
    registry: ToolRegistry,
    port: PhonePort,
    settingsRepository: SettingsRepository
) {
    val session = PhoneSession(enabled = {
        settingsRepository.agentSettings.value.phoneControlEnabled
    })
    val controller = PhoneController(
        port = port,
        session = session,
        safetyConfig = {
            PhoneSafetyConfig(
                allowSensitiveApps = settingsRepository.agentSettings.value.phoneControlAllowSensitiveApps
            )
        }
    )
    registry.register(SafeAgentTool(PhoneStatusTool(controller)))
    registry.register(SafeAgentTool(PhoneScreenTool(controller)))
    registry.register(SafeAgentTool(PhoneOpenTool(controller)))
    registry.register(SafeAgentTool(PhoneTapTool(controller)))
    registry.register(SafeAgentTool(PhoneSwipeTool(controller)))
    registry.register(SafeAgentTool(PhoneTypeTool(controller)))
    registry.register(SafeAgentTool(PhoneKeyTool(controller)))
    registry.register(SafeAgentTool(PhoneWaitTool(controller)))
    registry.register(SafeAgentTool(PhoneRunTool(controller)))
    registry.register(SafeAgentTool(PhoneSystemTool(controller)))
    registry.register(SafeAgentTool(PhoneNotificationsTool(controller)))
}
