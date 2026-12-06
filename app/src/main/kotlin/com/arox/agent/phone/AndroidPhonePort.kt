package com.arox.agent.phone

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import com.arox.agent.core.tools.builtin.phone.BoundsParser
import com.arox.agent.core.tools.builtin.phone.PhoneActionResult
import com.arox.agent.core.tools.builtin.phone.PhoneAppInfo
import com.arox.agent.core.tools.builtin.phone.PhoneElement
import com.arox.agent.core.tools.builtin.phone.PhoneKey
import com.arox.agent.core.tools.builtin.phone.PhoneNotification
import com.arox.agent.core.tools.builtin.phone.PhoneObservation
import com.arox.agent.core.tools.builtin.phone.PhoneOpenResult
import com.arox.agent.core.tools.builtin.phone.PhonePort
import com.arox.agent.core.tools.builtin.phone.PhoneReadiness
import com.arox.agent.core.tools.builtin.phone.PhoneToggle
import com.arox.agent.platform.privilege.PrivilegeManager
import com.arox.agent.platform.privilege.UiNode
import com.arox.agent.platform.privilege.UiAction
import com.arox.agent.platform.privilege.accessibility.ApexAccessibilityService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay

/**
 * # Android Phone Port —— [PhonePort] 的宿主实现
 *
 * 通道优先级与既有 UI 工具族一致：**无障碍语义操作优先，Root / Shizuku
 * shell 回落**（[PrivilegeManager.executeUiAction] 内部已做该选择）。
 *
 * - 观察：`PrivilegeManager.getUiTree`（真实嵌套树；节点带 editable /
 *   password / focused 标志）→ 过滤不可见节点 → [PhoneElement] 清单；
 * - 打开应用：先 `PackageManager`（清单 `<queries>` 声明了 MAIN/LAUNCHER
 *   意图，包可见性按该声明放行），后台启动受限时回落 shell `monkey`；
 * - 系统开关：`svc` / `cmd` / `settings` 白名单命令（需 Shizuku / Root；
 *   app 自身 uid 通常无权写 secure/global 设置，失败如实回报）；
 * - 无障碍自修复：经 shell 把本应用的 AccessibilityService 写回
 *   `enabled_accessibility_services`（与业界同类「自动恢复无障碍」对齐）。
 *
 * 所有方法不抛异常：失败折叠为 `success=false` + 可行动文案。
 */
@Singleton
class AndroidPhonePort @Inject constructor(
    private val privilege: PrivilegeManager,
    @ApplicationContext private val context: Context
) : PhonePort {

    override suspend fun readiness(): PhoneReadiness {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val tier = when {
            privilege.rootAvailable.value -> "ROOT"
            privilege.shizukuAvailable.value -> "SHIZUKU"
            else -> "NONE"
        }
        return PhoneReadiness(
            accessibilityEnabled = isAccessibilityEnabled(),
            screenOn = power?.isInteractive ?: true,
            locked = keyguard?.isKeyguardLocked ?: false,
            privilege = tier
        )
    }

    override suspend fun foregroundPackage(): String? =
        ApexAccessibilityService.instance?.getForegroundPackage()

    override suspend fun observe(maxElements: Int): PhoneObservation {
        val now = SystemClock.elapsedRealtime()
        val tree = privilege.getUiTree()
        val size = screenSize()
        if (!tree.success) {
            return PhoneObservation(
                width = size.first, height = size.second,
                foregroundPackage = "", foregroundLabel = "",
                elements = emptyList(), truncated = false,
                warnings = listOf(tree.treeXml.ifBlank { "Accessibility tree unavailable" }),
                capturedAt = now
            )
        }
        val elements = mutableListOf<PhoneElement>()
        fun visit(node: UiNode) {
            if (elements.size >= SCAN_LIMIT) return
            val bounds = BoundsParser.parse(node.bounds)
            if (bounds != null && (node.text.isNotBlank() || node.contentDescription.isNotBlank() ||
                    node.clickable || node.editable || node.scrollable)
            ) {
                elements += PhoneElement(
                    index = elements.size + 1,
                    text = node.text.take(TEXT_CAP),
                    description = node.contentDescription.take(TEXT_CAP),
                    resourceId = node.resourceId,
                    className = node.className,
                    centerX = (bounds[0] + bounds[2]) / 2,
                    centerY = (bounds[1] + bounds[3]) / 2,
                    width = bounds[2] - bounds[0],
                    height = bounds[3] - bounds[1],
                    clickable = node.clickable,
                    editable = node.editable,
                    scrollable = node.scrollable,
                    password = node.password,
                    enabled = node.enabled,
                    focused = node.focused
                )
            }
            node.children.forEach { visit(it) }
        }
        // 嵌套树优先；无嵌套树的实现（uiautomator 回落）用扁平视图
        (tree.roots.ifEmpty { tree.nodes }).forEach { visit(it) }
        val pkg = ApexAccessibilityService.instance?.getForegroundPackage().orEmpty()
        return PhoneObservation(
            width = size.first, height = size.second,
            foregroundPackage = pkg,
            foregroundLabel = appLabel(pkg),
            elements = elements,
            truncated = elements.size >= SCAN_LIMIT,
            capturedAt = now
        )
    }

    override suspend fun openApp(query: String): PhoneOpenResult {
        val apps = launchableApps()
        val q = query.trim()
        val match = apps.firstOrNull { it.packageName.equals(q, ignoreCase = true) }
            ?: apps.firstOrNull { it.label.equals(q, ignoreCase = true) }
            ?: apps.firstOrNull { it.label.contains(q, ignoreCase = true) }
            ?: apps.firstOrNull { it.packageName.contains(q, ignoreCase = true) }
            ?: return PhoneOpenResult.NotFound(
                query,
                apps.filter { it.label.startsWith(q, ignoreCase = true) }.take(SUGGESTION_LIMIT)
            )
        val intent: Intent? = context.packageManager.getLaunchIntentForPackage(match.packageName)
        var launched = false
        var reason = ""
        if (intent != null) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                context.startActivity(intent)
                launched = true
            } catch (e: Exception) {
                // 后台启动受限（Android 10+ BAL）/ 厂商拦截 → 落 shell
                reason = e.message ?: e::class.java.simpleName
            }
        }
        if (!launched) {
            // Shizuku / Root 的 monkey 启动不受后台启动限制
            val shell = privilege.executeShell(
                "monkey -p ${match.packageName} -c android.intent.category.LAUNCHER 1 2>/dev/null"
            )
            if (!shell.success) {
                return PhoneOpenResult.Failed(
                    "startActivity 被拒（$reason）且 shell 启动失败（${shell.output.take(120)}）；" +
                        "请确认 Shizuku / Root 可用，或请用户手动打开该应用。"
                )
            }
        }
        return PhoneOpenResult.Opened(match.packageName, match.label)
    }

    override suspend fun listApps(limit: Int): List<PhoneAppInfo> =
        launchableApps().take(limit.coerceIn(1, 400))

    override suspend fun tap(x: Int, y: Int, long: Boolean): PhoneActionResult {
        if (long) {
            val swipe = privilege.executeUiAction(UiAction.Swipe(x, y, x, y, 1000))
            return swipe.toResult("long-press ($x,$y)")
        }
        return privilege.executeUiAction(UiAction.Click(x, y)).toResult("tap ($x,$y)")
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): PhoneActionResult =
        privilege.executeUiAction(UiAction.Swipe(x1, y1, x2, y2, durationMs)).toResult("swipe")

    override suspend fun typeText(text: String, replace: Boolean): PhoneActionResult {
        if (replace) {
            return privilege.executeUiAction(UiAction.InputText(text)).toResult("type")
        }
        // 追加语义：ACTION_SET_TEXT 整段替换 → 读出当前文本做前缀
        val current = focusedText()
        return if (current != null) {
            privilege.executeUiAction(UiAction.InputText(current + text)).toResult("type")
        } else {
            privilege.executeUiAction(UiAction.InputText(text)).toResult("type")
        }
    }

    override suspend fun pressKey(key: PhoneKey): PhoneActionResult =
        privilege.executeUiAction(UiAction.PressKey(key.keyCode)).toResult("key ${key.name}")

    override suspend fun listNotifications(limit: Int): List<PhoneNotification> {
        val shell = privilege.executeShell("dumpsys notification --noredact 2>/dev/null | head -c ${NOTIFICATION_SCAN_CHARS}")
        if (!shell.success && shell.output.isBlank()) return emptyList()
        return parseNotifications(shell.output, limit)
    }

    override suspend fun setSystem(toggle: PhoneToggle, state: Boolean?): PhoneActionResult {
        val current = currentState(toggle)
        val target = state ?: !(current == "1" || current == "true" || current.equals("enabled", true))
        val command = when (toggle) {
            PhoneToggle.WIFI -> "svc wifi ${if (target) "enable" else "disable"}"
            PhoneToggle.BLUETOOTH -> "svc bluetooth ${if (target) "enable" else "disable"}"
            PhoneToggle.AIRPLANE_MODE ->
                "settings put global airplane_mode_on ${if (target) 1 else 0} && " +
                    "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $target >/dev/null 2>&1 || true"
            PhoneToggle.FLASHLIGHT -> "cmd camera set-torch-mode ${if (target) "on" else "off"}"
            PhoneToggle.AUTO_ROTATE -> "settings put system accelerometer_rotation ${if (target) 1 else 0}"
            PhoneToggle.DO_NOT_DISTURB -> "cmd notification set_dnd ${if (target) "priority" else "off"}"
            PhoneToggle.LOCATION -> "cmd location set-location-enabled $target"
        }
        val result = privilege.executeShell(command)
        delay(300)
        val after = currentState(toggle)
        val afterState = when (after.lowercase()) {
            "1", "true", "enabled", "on", "priority", "2", "3" -> true
            "0", "false", "disabled", "off", "null", "" -> false
            else -> null
        }
        val targetWord = if (target) "on" else "off"
        return when {
            !result.success && result.output.isNotBlank() ->
                PhoneActionResult(false, "${toggle.name} 切换失败（需 Shizuku / Root）：${result.output.take(160)}")
            afterState == null || afterState == target ->
                PhoneActionResult(true, "${toggle.name} → $targetWord（was $current, now $after）")
            else ->
                PhoneActionResult(false, "${toggle.name} 未生效（当前 $after）：该命令在当前系统 / 权限档不可用")
        }
    }

    override suspend fun setBrightness(level: Int): PhoneActionResult {
        val result = privilege.executeShell(
            "settings put system screen_brightness_mode 0 && settings put system screen_brightness $level"
        )
        return if (result.success) {
            PhoneActionResult(true, "brightness=$level")
        } else {
            PhoneActionResult(false, "亮度设置失败（需 Shizuku / Root 或「修改系统设置」权限）：${result.output.take(160)}")
        }
    }

    override suspend fun repairAccessibility(): PhoneActionResult {
        val component = ComponentName(context, ApexAccessibilityService::class.java).flattenToString()
        val resolver = context.contentResolver
        val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val alreadyListed = enabled.split(':').any { it.trim().equals(component, ignoreCase = true) }
        if (!alreadyListed) {
            val merged = if (enabled.isBlank()) component else "$enabled:$component"
            val put = privilege.executeShell("settings put secure enabled_accessibility_services '$merged'")
            if (!put.success) {
                return PhoneActionResult(
                    false,
                    "写入无障碍服务列表失败（需要 Shizuku 或 Root）：${put.output.take(160)}"
                )
            }
        }
        privilege.executeShell("settings put secure accessibility_enabled 1")
        delay(REPAIR_SETTLE_MS)
        val on = isAccessibilityEnabled()
        return if (on) {
            PhoneActionResult(true, "无障碍服务已开启（经 shell 写回）。")
        } else {
            PhoneActionResult(
                false,
                "服务已写入系统列表但尚未连上：部分系统要求在「设置 → 无障碍」里手动点亮一次，或需重新打开应用。"
            )
        }
    }

    // ── 内部 ──────────────────────────────────────────────────────

    private fun isAccessibilityEnabled(): Boolean {
        if (ApexAccessibilityService.instance != null) return true
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
        val self = context.packageName
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.packageName == self }
    }

    private fun focusedText(): String? {
        val service = ApexAccessibilityService.instance ?: return null
        val root = service.rootInActiveWindow ?: return null
        try {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
            try {
                return focused.text?.toString()
            } finally {
                focused.recycle()
            }
        } finally {
            root.recycle()
        }
    }

    private fun screenSize(): Pair<Int, Int> {
        val metrics = context.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun launchableApps(): List<PhoneAppInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            context.packageManager.queryIntentActivities(intent, 0)
        }.getOrDefault(emptyList())
        return resolved
            .map { PhoneAppInfo(it.activityInfo.packageName, it.loadLabel(context.packageManager).toString()) }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    private fun appLabel(packageName: String): String {
        if (packageName.isBlank()) return ""
        return runCatching {
            context.packageManager.getApplicationLabel(
                context.packageManager.getApplicationInfo(packageName, 0)
            ).toString()
        }.getOrDefault("")
    }

    private suspend fun currentState(toggle: PhoneToggle): String {
        val query = when (toggle) {
            PhoneToggle.WIFI -> "settings get global wifi_on"
            PhoneToggle.BLUETOOTH -> "settings get global bluetooth_on"
            PhoneToggle.AIRPLANE_MODE -> "settings get global airplane_mode_on"
            PhoneToggle.FLASHLIGHT -> "dumpsys camera 2>/dev/null | grep -m1 -o 'torch_mode=[a-z]*' | cut -d= -f2"
            PhoneToggle.AUTO_ROTATE -> "settings get system accelerometer_rotation"
            PhoneToggle.DO_NOT_DISTURB -> "settings get global zen_mode"
            PhoneToggle.LOCATION -> "settings get secure location_enable"
        }
        return privilege.executeShell(query).output.trim().take(24)
    }

    private fun com.arox.agent.platform.privilege.UiResult.toResult(label: String): PhoneActionResult =
        if (success) PhoneActionResult(true, label)
        else PhoneActionResult(false, message.ifBlank { "rejected" })

    private fun parseNotifications(dump: String, limit: Int): List<PhoneNotification> {
        val recordStart = Regex("^\\s*NotificationRecord\\((.*?)\\s+pkg=(\\S+)")
        val titleLine = Regex("android\\.title=String\\s*\\((.*?)\\)")
        val textLine = Regex("android\\.text=String\\s*\\((.*?)\\)")
        val out = mutableListOf<PhoneNotification>()
        var key = ""
        var pkg = ""
        var title = ""
        var text = ""
        fun flush() {
            if (key.isNotBlank()) {
                out += PhoneNotification(key, pkg, title, text)
            }
        }
        dump.lineSequence().forEach { line ->
            val header = recordStart.find(line)
            if (header != null) {
                flush()
                key = header.groupValues[1].trim()
                pkg = header.groupValues[2]
                title = ""
                text = ""
                return@forEach
            }
            if (key.isNotBlank()) {
                titleLine.find(line)?.let { title = it.groupValues[1].trim() }
                textLine.find(line)?.let { text = it.groupValues[1].trim() }
            }
        }
        flush()
        return out.asReversed().take(limit.coerceIn(1, 50))
    }

    private companion object {
        /** 单次观察最多扫描的节点数（防巨树）。 */
        const val SCAN_LIMIT = 600

        /** 节点文本截断（内存与输出都受益）。 */
        const val TEXT_CAP = 200

        /** 未命中时的候选数。 */
        const val SUGGESTION_LIMIT = 8

        /** 通知扫描字节上限。 */
        const val NOTIFICATION_SCAN_CHARS = 24_000

        /** 无障碍写回后的等待（服务绑定需要时间）。 */
        const val REPAIR_SETTLE_MS = 1_200L
    }
}
