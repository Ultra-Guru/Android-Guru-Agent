package com.arox.agent.core.tools.builtin.phone

/**
 * # Phone Control 模型 —— 手机操控工具族的纯 Kotlin 数据契约
 *
 * 工具族（`Phone*`）只依赖本文件的模型与 [PhonePort] 端口，Android 实现住在
 * 宿主层（无障碍 / Root / Shizuku 链路）。设计对标并超越业界同类
 * （dsh-go 手机操控）：**带编号的屏幕观察 + 一步一验证的动作 + 批量脚本 +
 * 确定性安全策略**，全部可在 JVM 上单测。
 */

/** 系统按键（keyCode 与 Android `KeyEvent` 常量同值；shellName 供 `input keyevent` 回落）。 */
enum class PhoneKey(val keyCode: Int, val shellName: String) {
    BACK(4, "KEYCODE_BACK"),
    HOME(3, "KEYCODE_HOME"),
    RECENTS(187, "KEYCODE_APP_SWITCH"),
    ENTER(66, "KEYCODE_ENTER"),
    DELETE(67, "KEYCODE_DEL"),
    TAB(61, "KEYCODE_TAB"),
    ESCAPE(111, "KEYCODE_ESCAPE"),
    NOTIFICATIONS(83, "KEYCODE_NOTIFICATION"),
    WAKE(224, "KEYCODE_WAKEUP"),
    VOLUME_UP(24, "KEYCODE_VOLUME_UP"),
    VOLUME_DOWN(25, "KEYCODE_VOLUME_DOWN");

    companion object {
        /** 名称解析（大小写不敏感；未知返回 null）。 */
        fun fromName(raw: String?): PhoneKey? {
            val name = raw?.trim()?.uppercase() ?: return null
            return entries.firstOrNull { it.name == name }
        }
    }
}

/** 可由 [PhoneSystem] 切换的系统开关（白名单——安全类设置不在此列）。 */
enum class PhoneToggle(val shellWord: String) {
    WIFI("wifi"),
    BLUETOOTH("bluetooth"),
    AIRPLANE_MODE("airplane"),
    FLASHLIGHT("flashlight"),
    AUTO_ROTATE("auto-rotate"),
    DO_NOT_DISTURB("dnd"),
    LOCATION("location");

    companion object {
        /** 名称解析（大小写不敏感；`DND` 作为 DO_NOT_DISTURB 别名）。 */
        fun fromName(raw: String?): PhoneToggle? {
            val name = raw?.trim()?.uppercase() ?: return null
            if (name == "DND") return DO_NOT_DISTURB
            return entries.firstOrNull { it.name == name }
        }
    }
}

/** 屏幕上被观察到的单个元素（已脱敏、带稳定编号——编号只在本次观察内有效）。 */
data class PhoneElement(
    val index: Int,
    val text: String,
    val description: String,
    val resourceId: String,
    val className: String,
    val centerX: Int,
    val centerY: Int,
    val width: Int,
    val height: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val password: Boolean,
    val enabled: Boolean,
    val focused: Boolean
) {
    /** 展示名：文本优先，其次内容描述。 */
    val label: String get() = text.ifBlank { description }

    /** 可操作（点击 / 输入 / 滚动任一）。 */
    val actionable: Boolean get() = clickable || editable || scrollable

    /** 查找匹配：label 等于或包含 [query]（大小写无关）。 */
    fun matchesText(query: String): Boolean {
        if (query.isBlank()) return false
        val q = query.trim()
        return label.contains(q, ignoreCase = true)
    }

    /** 资源 id 匹配：完整 id 或 `:id/` 之后的短名（大小写无关）。 */
    fun matchesId(query: String): Boolean {
        if (query.isBlank()) return false
        val q = query.trim()
        val full = resourceId.equals(q, ignoreCase = true)
        val short = resourceId.substringAfter(":id/").equals(q, ignoreCase = true)
        val tail = resourceId.endsWith("/$q", ignoreCase = true)
        return full || short || tail
    }
}

/** 一次屏幕观察（编号元素的快照 + 前台信息）。 */
data class PhoneObservation(
    val width: Int,
    val height: Int,
    val foregroundPackage: String,
    val foregroundLabel: String,
    val elements: List<PhoneElement>,
    val truncated: Boolean,
    val warnings: List<String> = emptyList(),
    val capturedAt: Long
)

/** 操控就绪状态（无障碍 / 亮屏 / 锁屏 / 特权档）。 */
data class PhoneReadiness(
    val accessibilityEnabled: Boolean,
    val screenOn: Boolean,
    val locked: Boolean,
    /** `ROOT` / `SHIZUKU` / `NONE`。 */
    val privilege: String
) {
    /** 能否观察与操作（无障碍开启 + 亮屏 + 未锁屏）。 */
    val ready: Boolean get() = accessibilityEnabled && screenOn && !locked
}

/** 一次动作的结果。 */
data class PhoneActionResult(
    val success: Boolean,
    val message: String
)

/** 打开应用的结果。 */
sealed interface PhoneOpenResult {
    data class Opened(val packageName: String, val label: String) : PhoneOpenResult
    data class NotFound(val query: String, val suggestions: List<PhoneAppInfo>) : PhoneOpenResult
    data class Failed(val reason: String) : PhoneOpenResult
}

/** 已安装应用（包名 + 显示名）。 */
data class PhoneAppInfo(
    val packageName: String,
    val label: String
)

/** 通知条目（只读视图）。 */
data class PhoneNotification(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String
)
