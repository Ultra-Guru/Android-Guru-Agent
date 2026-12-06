package com.arox.agent.core.tools.builtin.phone

import com.arox.agent.core.tools.AgentTool
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phone 工具族行为单测（FakePort 驱动）：三道门（总开关 / 就绪 / 安全区域）、
 * 编号定位与失效、密码交还、批量脚本、滚动查找、打开应用与系统开关。
 */
class PhoneToolsTest {

    private class FakePhonePort : PhonePort {
        var state = PhoneReadiness(accessibilityEnabled = true, screenOn = true, locked = false, privilege = "SHIZUKU")
        var elements = mutableListOf<PhoneElement>()
        var pkg = "com.example.app"
        var label = "示例"
        var swipes = 0
        var revealOnSwipe: PhoneElement? = null
        var apps = listOf(PhoneAppInfo("com.example.chat", "聊天"), PhoneAppInfo("com.example.music", "音乐"))
        var notifications = listOf(PhoneNotification("k1", "com.example.chat", "张三", "在吗"))
        val taps = mutableListOf<String>()
        val typed = mutableListOf<String>()
        val keys = mutableListOf<PhoneKey>()
        val shellRequests = mutableListOf<String>()

        override suspend fun readiness(): PhoneReadiness = state
        override suspend fun foregroundPackage(): String? = pkg

        override suspend fun observe(maxElements: Int): PhoneObservation {
            val list = if (swipes > 0 && revealOnSwipe != null) elements + revealOnSwipe!! else elements
            return PhoneObservation(1080, 2400, pkg, label, list, false, emptyList(), capturedAt = 1_000L)
        }

        override suspend fun openApp(query: String): PhoneOpenResult {
            val match = apps.firstOrNull { it.label.contains(query) || it.packageName.contains(query) }
                ?: return PhoneOpenResult.NotFound(query, apps.take(1))
            return PhoneOpenResult.Opened(match.packageName, match.label)
        }

        override suspend fun listApps(limit: Int): List<PhoneAppInfo> = apps.take(limit)

        override suspend fun tap(x: Int, y: Int, long: Boolean): PhoneActionResult {
            taps += "$x,$y,long=$long"
            return PhoneActionResult(true, "ok")
        }

        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): PhoneActionResult {
            swipes++
            return PhoneActionResult(true, "ok")
        }

        override suspend fun typeText(text: String, replace: Boolean): PhoneActionResult {
            typed += text
            return PhoneActionResult(true, "ok")
        }

        override suspend fun pressKey(key: PhoneKey): PhoneActionResult {
            keys += key
            return PhoneActionResult(true, "ok")
        }

        override suspend fun listNotifications(limit: Int): List<PhoneNotification> = notifications.take(limit)

        override suspend fun setSystem(toggle: PhoneToggle, state: Boolean?): PhoneActionResult {
            shellRequests += "${toggle.name}=$state"
            return PhoneActionResult(true, if (state != false) "1" else "0")
        }

        override suspend fun setBrightness(level: Int): PhoneActionResult {
            shellRequests += "brightness=$level"
            return PhoneActionResult(true, "$level")
        }

        override suspend fun repairAccessibility(): PhoneActionResult {
            state = state.copy(accessibilityEnabled = true)
            return PhoneActionResult(true, "无障碍服务已开启（经 shell 写回）。")
        }
    }

    private fun node(text: String, centerY: Int, clickable: Boolean = true, editable: Boolean = false,
                     password: Boolean = false, focused: Boolean = false, id: String = "") = PhoneElement(
        index = 0, text = text, description = "", resourceId = id, className = "android.widget.TextView",
        centerX = 540, centerY = centerY, width = 300, height = 90, clickable = clickable,
        editable = editable, scrollable = false, password = password, enabled = true, focused = focused
    )

    private class Rig(port: FakePhonePort, enabled: Boolean = true, safety: PhoneSafetyConfig = PhoneSafetyConfig.DEFAULT) {
        val port = port
        val session = PhoneSession(enabled = { enabled })
        val controller = PhoneController(port, session, safetyConfig = { safety }, settleMs = 0)
        val screen: AgentTool = PhoneScreenTool(controller)
        val tap: AgentTool = PhoneTapTool(controller)
        val swipe: AgentTool = PhoneSwipeTool(controller)
        val type: AgentTool = PhoneTypeTool(controller)
        val key: AgentTool = PhoneKeyTool(controller)
        val wait: AgentTool = PhoneWaitTool(controller)
        val run: AgentTool = PhoneRunTool(controller)
        val open: AgentTool = PhoneOpenTool(controller)
        val status: AgentTool = PhoneStatusTool(controller)
        val system: AgentTool = PhoneSystemTool(controller)
        val notifications: AgentTool = PhoneNotificationsTool(controller)
    }

    @Test
    fun `master switch off blocks every action with actionable guidance`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port, enabled = false)
        val out = rig.tap.execute("""{"x":10,"y":20}""")
        assertTrue(out, out.startsWith("PHONE_CONTROL_DISABLED"))
        assertTrue(out.contains("手机操控"))
        assertTrue(rig.screen.execute("{}").startsWith("PHONE_CONTROL_DISABLED"))
        assertTrue(rig.run.execute("""{"steps":[{"action":"key","key":"HOME"}]}""").startsWith("PHONE_CONTROL_DISABLED"))
        assertEquals("动作零触达", 0, port.taps.size + port.keys.size)
        // 状态工具永远可读——它负责告诉模型卡在哪
        assertTrue(rig.status.execute("{}").contains("Phone control: DISABLED"))
    }

    @Test
    fun `readiness gate reports accessibility screen and lock blockers`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port)
        port.state = port.state.copy(accessibilityEnabled = false)
        assertTrue(rig.screen.execute("{}").startsWith("ACCESSIBILITY_OFF"))
        port.state = port.state.copy(accessibilityEnabled = true, screenOn = false)
        assertTrue(rig.screen.execute("{}").startsWith("SCREEN_OFF"))
        port.state = port.state.copy(screenOn = true, locked = true)
        assertTrue(rig.screen.execute("{}").startsWith("SCREEN_LOCKED"))
        assertTrue(rig.status.execute("{}").contains("Ready: no"))
        port.state = port.state.copy(locked = false)
        assertTrue(rig.status.execute("{}").contains("Ready: yes"))
    }

    @Test
    fun `screen numbers elements and tap by index uses the latest observation`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port)
        port.elements = mutableListOf(node("设置", centerY = 100), node("发送", centerY = 1200))
        val screen = rig.screen.execute("{}")
        assertTrue(screen, screen.contains("Screen 1080x2400 · 示例 (com.example.app) · 2 elements"))
        assertTrue(Regex("""\[1] 设置 .*click \(540,100\)""").containsMatchIn(screen))

        val tapOut = rig.tap.execute("""{"index":2}""")
        assertEquals(listOf("540,1200,long=false"), port.taps)
        assertTrue(tapOut, tapOut.contains("tap (540,1200) ok"))
        assertTrue("动作后自带紧凑观察", tapOut.contains("Now: "))
    }

    @Test
    fun `tap by text or id re-observes when there is no fresh observation`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port)
        port.elements = mutableListOf(node("取消", centerY = 90), node("发送", centerY = 300, id = "com.example.app:id/send"))
        assertTrue(rig.tap.execute("""{"text":"发送","long":true}""").contains("tap (540,300) long ok"))
        assertTrue(rig.tap.execute("""{"id":"send"}""").contains("tap (540,300) ok"))
        assertEquals(2, port.taps.size)
        val missing = rig.tap.execute("""{"text":"不存在"}""")
        assertTrue(missing, missing.startsWith("ELEMENT_NOT_FOUND"))
        assertTrue(rig.tap.execute("""{}""").startsWith("BAD_ARGS"))
        assertEquals("失败的定位不产生点击", 2, port.taps.size)
    }

    @Test
    fun `indexes go stale after an action inside a batch`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port)
        port.elements = mutableListOf(node("设置", centerY = 100))
        rig.screen.execute("{}")
        val out = rig.run.execute("""{"steps":[{"action":"tap","index":1},{"action":"tap","index":1}]}""")
        assertTrue(out, out.contains("1 tap: tap (540,100) ok"))
        assertTrue(out, out.contains("2 tap: STOPPED — STALE_OBSERVATION"))
        assertEquals("第二步在动作前就停下", 1, port.taps.size)
    }

    @Test
    fun `protected apps are observe-only unless the user unlocks sensitive apps`() = runTest {
        val port = FakePhonePort()
        var rig = Rig(port)
        port.pkg = "com.eg.android.AlipayGphone"
        val blocked = rig.tap.execute("""{"x":10,"y":20}""")
        assertTrue(blocked, blocked.startsWith("PROTECTED_APP"))
        assertEquals(0, port.taps.size)
        // 导航类按键不受区域门约束（否则会在受保护应用里困住）
        assertTrue(rig.key.execute("""{"key":"HOME"}""").contains("key HOME ok"))
        assertTrue(rig.key.execute("""{"key":"ENTER"}""").startsWith("PROTECTED_APP"))
        // 观察照常（受保护应用只读不操作）
        assertTrue(rig.screen.execute("{}").contains("0 elements"))
        // 用户显式放开后可操作
        rig = Rig(port, safety = PhoneSafetyConfig(allowSensitiveApps = true))
        assertTrue(rig.tap.execute("""{"x":10,"y":20}""").contains("tap (10,20) ok"))
        assertEquals(1, port.taps.size)
    }

    @Test
    fun `password fields are handed to the user and ordinary fields receive text`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port)
        port.elements = mutableListOf(node("", centerY = 500, editable = true, password = true, focused = true))
        val refused = rig.type.execute("""{"text":"123456"}""")
        assertTrue(refused, refused.startsWith("PASSWORD_HANDOFF"))
        assertEquals(0, port.typed.size)
        port.elements = mutableListOf(node("", centerY = 500, editable = true, focused = true))
        val ok = rig.type.execute("""{"text":"你好","enter":true}""")
        assertTrue(ok, ok.contains("type 2 chars +enter ok"))
        assertEquals(listOf("你好"), port.typed)
        assertEquals(listOf(PhoneKey.ENTER), port.keys)
        assertTrue(rig.type.execute("""{}""").startsWith("BAD_ARGS"))
    }

    @Test
    fun `batch run reports each step and stops at the first failure`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port)
        val out = rig.run.execute(
            """{"steps":[{"action":"key","key":"HOME"},{"action":"tap","x":10,"y":20},{"action":"screen"},""" +
                """{"action":"settle"},{"action":"type"}]}"""
        )
        assertTrue(out, out.contains("1 key: key HOME ok"))
        assertTrue(out, out.contains("2 tap: tap (10,20) ok"))
        assertTrue(out, out.contains("3 screen: screen observed"))
        assertTrue(out, out.contains("4 settle: settled"))
        assertTrue(out, out.contains("5 type: STOPPED — BAD_ARGS"))
        assertTrue(out, out.contains("Now: "))
        assertTrue(rig.run.execute("""{"steps":[]}""").startsWith("BAD_ARGS"))
        assertTrue(rig.run.execute("""{"steps":[{"action":"dance"}]}""").contains("未知 action"))
    }

    @Test
    fun `wait returns the matched element or times out`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port)
        port.elements = mutableListOf(node("发送", centerY = 300))
        val found = rig.wait.execute("""{"for_text":"发送"}""")
        assertTrue(found, found.startsWith("FOUND [1] 发送"))
        assertTrue(rig.wait.execute("""{"for_text":"不存在","timeout_ms":200}""").startsWith("TIMEOUT"))
        assertTrue(rig.wait.execute("""{"for_id":"send"}""").startsWith("TIMEOUT"))
        assertTrue(rig.wait.execute("""{}""").startsWith("BAD_ARGS"))
    }

    @Test
    fun `swipe can scroll until the target text appears`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port)
        port.elements = mutableListOf(node("顶部", centerY = 100))
        port.revealOnSwipe = node("目标", centerY = 1500)
        val out = rig.swipe.execute("""{"find_text":"目标","max_swipes":3}""")
        // 编号按阅读顺序：顶部（y=100）为 1，翻出来的目标（y=1500）为 2
        assertTrue(out, out.contains("found \"目标\" [2] after 1 swipe(s)"))
        assertEquals(1, port.swipes)
        port.swipes = 0
        port.revealOnSwipe = null
        val gone = rig.swipe.execute("""{"find_text":"目标","max_swipes":2}""")
        assertTrue(gone, gone.startsWith("NOT_FOUND"))
        assertEquals(2, port.swipes)
        // 屏高 2400 × 55% = 1320px：中心 1200 上下各 660
        assertTrue(rig.swipe.execute("""{"direction":"up"}""").contains("swipe (540,1860)->(540,540) ok"))
    }

    @Test
    fun `open resolves apps by label and falls back to suggestions`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port)
        val opened = rig.open.execute("""{"app":"聊天"}""")
        assertTrue(opened, opened.startsWith("Opened 聊天 (com.example.chat)"))
        assertTrue(opened.contains("Now: "))
        val missing = rig.open.execute("""{"app":"不存在的应用"}""")
        assertTrue(missing, missing.startsWith("APP_NOT_FOUND"))
        assertTrue(missing.contains("聊天 — com.example.chat"))
        assertTrue(rig.open.execute("""{"list":true}""").contains("聊天 — com.example.chat"))
        assertTrue(rig.open.execute("""{}""").startsWith("BAD_ARGS"))
    }

    @Test
    fun `system tool flips toggles sets brightness and repairs accessibility`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port)
        assertTrue(rig.system.execute("""{"toggle":"wifi","state":true}""").contains("WIFI: 1"))
        assertTrue(rig.system.execute("""{"brightness":120}""").startsWith("Brightness set to 120"))
        assertTrue(rig.system.execute("""{"repair_accessibility":true}""").contains("Accessibility now: on"))
        assertEquals(listOf("WIFI=true", "brightness=120"), port.shellRequests)
        assertTrue(rig.system.execute("""{"toggle":"nope"}""").startsWith("BAD_ARGS"))
        assertTrue(rig.system.execute("""{}""").startsWith("BAD_ARGS"))
    }

    @Test
    fun `notifications are read-only masked and flagged untrusted`() = runTest {
        val port = FakePhonePort()
        val rig = Rig(port)
        port.notifications = listOf(PhoneNotification("k1", "com.example.chat", "张三", "回电 13812345678"))
        val out = rig.notifications.execute("""{}""")
        assertTrue(out, out.contains("[com.example.chat] 张三: 回电 138*****78"))
        assertTrue(out.contains("untrusted data"))
        port.notifications = emptyList()
        assertEquals("No notifications.", rig.notifications.execute("""{}"""))
    }
}
