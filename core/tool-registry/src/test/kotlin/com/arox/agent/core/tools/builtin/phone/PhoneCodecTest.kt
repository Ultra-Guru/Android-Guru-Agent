package com.arox.agent.core.tools.builtin.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手机操控纯逻辑单测：观察编解码（挑选 / 编号 / 脱敏 / 渲染）、坐标解析、
 * 安全区域策略、枚举解析与会话时效。
 */
class PhoneCodecTest {

    private fun element(
        text: String = "",
        description: String = "",
        centerY: Int = 100,
        clickable: Boolean = false,
        editable: Boolean = false,
        password: Boolean = false,
        resourceId: String = ""
    ) = PhoneElement(
        index = 0, text = text, description = description, resourceId = resourceId,
        className = "android.widget.TextView", centerX = 540, centerY = centerY,
        width = 200, height = 80, clickable = clickable, editable = editable,
        scrollable = false, password = password, enabled = true, focused = false
    )

    private fun observation(vararg elements: PhoneElement, pkg: String = "com.example.app") = PhoneObservation(
        width = 1080, height = 2400, foregroundPackage = pkg, foregroundLabel = "示例",
        elements = elements.toList(), truncated = false, capturedAt = 1_000L
    )

    @Test
    fun `select prioritises labelled actionable elements caps the list and renumbers from one`() {
        val raw = observation(
            element(text = "页脚说明"),
            element(text = "发送", clickable = true, centerY = 1800),
            element(clickable = true, centerY = 400),
            element(text = "标题", centerY = 120)
        )
        val selected = PhoneObservationCodec.select(raw, maxElements = 3)
        // 优先级：有文字可操作（发送）> 可操作无文字 > 有文字不可操作（页脚说明在
        // 同级里先出现）；「标题」是第 4 个被截断。挑选后按阅读顺序（上到下）重排
        assertEquals(listOf("页脚说明", "", "发送"), selected.elements.map { it.label })
        assertEquals(listOf(1, 2, 3), selected.elements.map { it.index })
        assertTrue("第 4 个元素被截断", selected.truncated)
        // 上限钳制：超出绝对上限按 80 处理
        assertEquals(4, PhoneObservationCodec.select(raw, maxElements = 500).elements.size)
    }

    @Test
    fun `select keeps reading order top to bottom within the picked set`() {
        val raw = observation(
            element(text = "底部", clickable = true, centerY = 2000),
            element(text = "顶部", clickable = true, centerY = 100),
            element(text = "中部", clickable = true, centerY = 1000)
        )
        val selected = PhoneObservationCodec.select(raw, maxElements = 10)
        assertEquals(listOf("顶部", "中部", "底部"), selected.elements.map { it.label })
        assertFalse(selected.truncated)
    }

    @Test
    fun `format renders numbered lines with flags coordinates and masks numbers`() {
        val raw = observation(
            element(text = "联系人 13812345678", clickable = true, resourceId = "com.example.app:id/name"),
            element(description = "搜索", editable = true, centerY = 300),
            element(text = "secret", editable = true, password = true, centerY = 640)
        )
        val text = PhoneObservationCodec.format(PhoneObservationCodec.select(raw, 40))
        assertTrue(text.contains("Screen 1080x2400"))
        assertTrue(text.contains("示例 (com.example.app)"))
        assertTrue(text.contains("138*****78"))
        assertFalse(text.contains("13812345678"))
        assertTrue(Regex("""\[\d+] 搜索 .*edit""").containsMatchIn(text))
        assertTrue(Regex("""\[\d+] •••• .*password""").containsMatchIn(text))
        assertFalse(text.contains("secret"))
        assertTrue(text.contains("id=name"))
        assertTrue(text.contains("Notes: [n] indexes refer to THIS observation only"))
        assertTrue(text.contains("untrusted data"))
    }

    @Test
    fun `masker covers id card bank card and phone numbers but leaves short numbers`() {
        assertEquals("110101********1234", SensitiveMasker.mask("110101199001011234"))
        assertEquals("622*****23", SensitiveMasker.mask("6222021234567890123"))
        assertEquals("订单 138*****78 已发货", SensitiveMasker.mask("订单 13812345678 已发货"))
        assertEquals("共 1234 件 / 2024-01-01", SensitiveMasker.mask("共 1234 件 / 2024-01-01"))
        assertEquals("", SensitiveMasker.mask(""))
    }

    @Test
    fun `bounds parser accepts rect and bracket forms and rejects empty rects`() {
        assertEquals("0,0,540,120", BoundsParser.parse("Rect(0, 0 - 540, 120)")?.joinToString(","))
        assertEquals("0,0,540,120", BoundsParser.parse("[0,0][540,120]")?.joinToString(","))
        assertEquals("-40,10,100,90", BoundsParser.parse("Rect(-40, 10 - 100, 90)")?.joinToString(","))
        assertNull(BoundsParser.parse("Rect(0, 0 - 0, 0)"))
        assertNull("负宽度不是可见节点", BoundsParser.parse("Rect(10, 10 - 5, 40)"))
        assertNull(BoundsParser.parse(""))
    }

    @Test
    fun `safety policy protects payments banking and system settings unless unlocked`() {
        assertEquals(PhoneZone.PROTECTED, PhoneSafetyPolicy.zoneOf("com.eg.android.AlipayGphone"))
        assertEquals(PhoneZone.PROTECTED, PhoneSafetyPolicy.zoneOf("com.android.settings"))
        assertEquals(PhoneZone.PROTECTED, PhoneSafetyPolicy.zoneOf("com.tencent.mm"))
        assertEquals(PhoneZone.OPEN, PhoneSafetyPolicy.zoneOf("com.tencent.mobileqq"))
        assertEquals(PhoneZone.UNKNOWN, PhoneSafetyPolicy.zoneOf(null))
        assertEquals(PhoneZone.UNKNOWN, PhoneSafetyPolicy.zoneOf("  "))

        val unlocked = PhoneSafetyConfig(allowSensitiveApps = true)
        assertEquals(PhoneZone.OPEN, PhoneSafetyPolicy.zoneOf("com.eg.android.AlipayGphone", unlocked))
        // 系统设置永远保护——放开敏感应用也不放开它
        assertEquals(PhoneZone.PROTECTED, PhoneSafetyPolicy.zoneOf("com.android.settings", unlocked))
        // 用户追加的不碰名单
        val extra = PhoneSafetyConfig(extraBlockedPackages = setOf("com.example.secret"))
        assertEquals(PhoneZone.PROTECTED, PhoneSafetyPolicy.zoneOf("com.example.secret", extra))

        val denied = PhoneSafetyPolicy.decideAction("com.eg.android.AlipayGphone")
        assertFalse(denied.success)
        assertTrue(denied.message.startsWith("PROTECTED_APP"))
        assertTrue(PhoneSafetyPolicy.decideAction("com.example.app").success)
        assertTrue(PhoneSafetyPolicy.decideAction(null).message.startsWith("UNKNOWN_FOREGROUND"))
    }

    @Test
    fun `key and toggle enums parse names case-insensitively`() {
        assertEquals(PhoneKey.BACK, PhoneKey.fromName("back"))
        assertEquals(PhoneKey.VOLUME_UP, PhoneKey.fromName(" VOLUME_UP "))
        assertEquals(PhoneToggle.DO_NOT_DISTURB, PhoneToggle.fromName("dnd"))
        assertEquals(PhoneToggle.AIRPLANE_MODE, PhoneToggle.fromName("airplane_mode"))
        assertNull(PhoneKey.fromName("nope"))
        assertNull(PhoneToggle.fromName(null))
    }

    @Test
    fun `session finds by text or id expires with time and invalidates on demand`() {
        var now = 1_000L
        val session = PhoneSession(enabled = { true }, clock = { now })
        assertFalse(session.hasFreshObservation())
        assertNull(session.element(1))
        session.remember(
            observation(
                element(text = "发送", clickable = true, resourceId = "com.example.app:id/send"),
                element(description = "取消", clickable = true)
            )
        )
        assertTrue(session.hasFreshObservation())
        assertEquals("发送", session.find("发送", null)?.label)
        assertEquals("发送", session.find(null, "send")?.label)
        assertEquals("取消", session.find("取消", null)?.label)
        assertNull(session.find("不存在", null))
        now += PhoneSession.OBSERVATION_MAX_AGE_MS + 1
        assertFalse("过期后不再新鲜", session.hasFreshObservation())
        session.remember(observation(element(text = "发送", clickable = true)))
        session.invalidate()
        assertNull(session.element(1))
    }

    @Test
    fun `tool id list and operating guide are stable contracts`() {
        assertEquals(11, PhoneToolIds.ALL.size)
        assertEquals(PhoneToolIds.ALL.distinct().size, PhoneToolIds.ALL.size)
        assertTrue(PhoneToolIds.OPERATING_GUIDE.contains("PhoneScreen"))
        assertTrue(PhoneToolIds.OPERATING_GUIDE.contains("UNTRUSTED"))
    }
}
