package com.arox.agent.core.tools.builtin.phone

/**
 * # Phone Safety Policy —— 手机操控的确定性安全策略
 *
 * 与确认弹窗（权限门）正交：权限门回答「能不能调用这个工具」，本策略回答
 * 「在当前前台应用里允许做什么」。规则是确定性白 / 黑名单，全部可单测：
 *
 * | 区域 | 判定 | 允许 |
 * | --- | --- | --- |
 * | OPEN | 普通应用 | 观察 + 全部动作 |
 * | PROTECTED | 支付 / 银行 / 证券类应用、系统设置与权限页、系统 UI | 仅观察；动作一律交还用户 |
 * | UNKNOWN | 取不到前台（无障碍未就绪等） | 动作需先成功观察一次（[requireObservation]） |
 *
 * 支付类与系统设置默认「不碰」（业界同类的默认口径：支付、密码、验证码、
 * 系统设置由用户亲自操作），用户可在设置里显式放开敏感应用
 * （[PhoneSafetyConfig.allowSensitiveApps]）；密码框另有独立防线（[PhoneType]
 * 拒绝向 password 元素输入）。
 */
data class PhoneSafetyConfig(
    /** 显式放开支付 / 银行 / 证券类应用（系统设置与权限页永远保护）。 */
    val allowSensitiveApps: Boolean = false,
    /** 用户追加的「不碰」包名。 */
    val extraBlockedPackages: Set<String> = emptySet()
) {
    companion object {
        val DEFAULT = PhoneSafetyConfig()

        /** 永远保护的系统组件（设置 / 权限 / 系统 UI / 安装器）。 */
        val SYSTEM_PROTECTED: Set<String> = setOf(
            "com.android.settings",
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.certinstaller",
            "com.android.keychain",
            "com.android.vending.billing.InAppBillingService"
        )

        /** 默认不碰的支付 / 银行 / 证券类应用（放开开关只影响这一组）。 */
        val SENSITIVE_APPS: Set<String> = setOf(
            "com.eg.android.AlipayGphone",
            "com.unionpay",
            "com.icbc",
            "com.chinamworld.main",
            "com.cmbchina.cc",
            "com.bankcomm.Bankcomm",
            "com.android.bankabc",
            "com.cib.cibmb",
            "com.cebbank.mobile.cemb",
            "com.pingan.paces.ccms",
            "com.spdbccc.app",
            "com.citicbank.mobilebank",
            "com.psbc.mobilebank",
            "com.cmbc.mobile.mbank",
            "com.hxb.mobile.client",
            "com.cgbchina.xpt",
            "com.noahfund",
            "com.hexin.plat.android",
            "com.xueqiu.android",
            "com.tdx",
            "com.eastmoney.android.berlin",
            "com.tencent.mm"
        )
    }
}

/** 区域判定结果。 */
enum class PhoneZone {
    /** 普通应用：观察 + 动作。 */
    OPEN,

    /** 受保护应用：只观察，动作交还用户。 */
    PROTECTED,

    /** 取不到前台：动作前必须先有一次成功观察。 */
    UNKNOWN
}

object PhoneSafetyPolicy {

    /** 受保护区域的统一交还文案（动作工具原样回给模型）。 */
    const val PROTECTED_MESSAGE =
        "PROTECTED_APP: 这个应用受保护（支付 / 金融 / 系统设置），按安全策略交还用户亲自操作。" +
            "你可以继续用 PhoneScreen 观察并在旁边给出说明；需要用户完成的步骤请明确告诉用户。"

    /** 未知前台的交还文案。 */
    const val UNKNOWN_MESSAGE =
        "UNKNOWN_FOREGROUND: 取不到当前前台应用（无障碍未就绪或屏幕锁定）。" +
            "先用 PhoneStatus / PhoneScreen 确认就绪状态。"

    /** 判定前台应用所在区域。 */
    fun zoneOf(foregroundPackage: String?, config: PhoneSafetyConfig = PhoneSafetyConfig.DEFAULT): PhoneZone {
        val pkg = foregroundPackage?.trim()?.takeIf { it.isNotBlank() } ?: return PhoneZone.UNKNOWN
        if (pkg in PhoneSafetyConfig.SYSTEM_PROTECTED) return PhoneZone.PROTECTED
        if (!config.allowSensitiveApps && pkg in PhoneSafetyConfig.SENSITIVE_APPS) return PhoneZone.PROTECTED
        if (pkg in config.extraBlockedPackages) return PhoneZone.PROTECTED
        return PhoneZone.OPEN
    }

    /** 动作是否放行；不放行时给出原因。 */
    fun decideAction(foregroundPackage: String?, config: PhoneSafetyConfig = PhoneSafetyConfig.DEFAULT): PhoneActionResult {
        return when (zoneOf(foregroundPackage, config)) {
            PhoneZone.OPEN -> PhoneActionResult(true, "allowed")
            PhoneZone.PROTECTED -> PhoneActionResult(false, PROTECTED_MESSAGE)
            PhoneZone.UNKNOWN -> PhoneActionResult(false, UNKNOWN_MESSAGE)
        }
    }
}
