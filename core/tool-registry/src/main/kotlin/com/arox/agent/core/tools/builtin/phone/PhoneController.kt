package com.arox.agent.core.tools.builtin.phone

import com.arox.agent.core.tools.builtin.phone.PhoneObservationCodec.DEFAULT_MAX_ELEMENTS
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** 参数解析（宽容：缺键 / 类型不符一律返回 null，由工具给出可行动的错误）。 */
internal object PhoneArgs {
    fun obj(arguments: String): JsonObject = runCatching {
        Json.parseToJsonElement(arguments) as? JsonObject
    }.getOrNull() ?: JsonObject(emptyMap())

    private fun JsonObject.primitive(key: String): JsonPrimitive? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }

    fun JsonObject.int(key: String): Int? = primitive(key)?.intOrNull
    fun JsonObject.long(key: String): Long? = primitive(key)?.intOrNull?.toLong()
    fun JsonObject.bool(key: String): Boolean? = primitive(key)?.booleanOrNull
    fun JsonObject.str(key: String): String? = primitive(key)?.takeIf { it.isString }?.content
        ?: primitive(key)?.takeIf { !it.isString }?.content
}

/**
 * # Phone Controller —— Phone 工具族共用的执行核
 *
 * 单动作工具与批量脚本（`PhoneRun`）都经由这里，保证四件事在每条路径上
 * 一致：总开关门 → 就绪检查 → 安全区域门 → 动作后失效旧编号并重新观察。
 * 纯 Kotlin + 协程，FakePort 下可完整单测。
 */
class PhoneController(
    /** 宿主端口（工具直接读取就绪状态 / 应用列表 / 通知等只读能力）。 */
    val port: PhonePort,
    /** 共享会话（工具读取开关与最近观察）。 */
    val session: PhoneSession,
    private val safetyConfig: () -> PhoneSafetyConfig = { PhoneSafetyConfig.DEFAULT },
    /** 动作后的界面稳定等待（ms）：动画 / 页面切换落定后再观察。 */
    private val settleMs: Long = DEFAULT_SETTLE_MS,
    /**
     * 观察时效的时钟源——**以控制器时钟为准**给观察盖时间戳：宿主端口各有时钟
     * （Android 用 elapsedRealtime、测试用假钟），直接比较端口时间戳会让每次
     * 观察都被判过期（编号永远不可用）。测试注入确定性时钟。
     */
    private val clock: () -> Long = System::currentTimeMillis
) {
    /** 总开关门：返回 null = 放行，否则为关闭态指引。 */
    fun gateEnabled(): String? = if (session.isEnabled()) null else session.disabledMessage()

    /** 就绪门：返回 null = 可以观察与操作，否则为第一条阻塞的解决指引。 */
    suspend fun gateReady(): String? {
        val r = port.readiness()
        return when {
            !r.accessibilityEnabled ->
                "ACCESSIBILITY_OFF: 无障碍服务未开启。请用户到「设置 → 无障碍 → Apex Agent」开启；" +
                    "有 Root / Shizuku 时可调用 PhoneSystem {\"repair_accessibility\": true} 自动写回。"
            !r.screenOn ->
                "SCREEN_OFF: 屏幕已熄灭。可用 PhoneKey {\"key\": \"WAKE\"} 点亮；请用户解锁后继续。"
            r.locked ->
                "SCREEN_LOCKED: 屏幕处于锁屏状态。密码 / 图案必须由用户亲自解锁——请提示用户解锁后继续。"
            else -> null
        }
    }

    /** 安全区域门（动作前）：返回 null = 放行。 */
    suspend fun gateZone(): String? {
        val foreground = if (session.hasFreshObservation()) {
            session.lastObservation?.foregroundPackage
        } else {
            port.foregroundPackage()
        }
        val decision = PhoneSafetyPolicy.decideAction(foreground, safetyConfig())
        return if (decision.success) null else decision.message
    }

    /** 观察 + 挑选 + 脱敏 + 记住。 */
    suspend fun observe(maxElements: Int = DEFAULT_MAX_ELEMENTS): PhoneObservation {
        val raw = port.observe(maxElements.coerceIn(1, PhoneObservationCodec.MAX_ELEMENTS_CAP))
        val selected = PhoneObservationCodec.select(raw.copy(capturedAt = clock()), maxElements)
        session.remember(selected)
        return selected
    }

    /** 动作后：旧编号作废 → 等界面稳定（批量脚本与单动作工具共用）。 */
    suspend fun settle() {
        session.invalidate()
        delay(settleMs)
    }

    /** 动作后的验证观察（紧凑清单）。 */
    suspend fun observeCompact(): String =
        PhoneObservationCodec.formatCompact(observe(VERIFY_MAX_ELEMENTS))

    /** 动作后：收尾 + 紧凑观察（单动作工具的返回体）。 */
    suspend fun verify(actionLabel: String): String {
        settle()
        return "$actionLabel\nNow: " + observeCompact()
    }

    suspend fun tap(x: Int, y: Int, long: Boolean): PhoneActionResult = port.tap(x, y, long)

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): PhoneActionResult =
        port.swipe(x1, y1, x2, y2, durationMs)

    suspend fun typeText(text: String, replace: Boolean): PhoneActionResult = port.typeText(text, replace)

    suspend fun pressKey(key: PhoneKey): PhoneActionResult = port.pressKey(key)

    companion object {
        /** 动作后的界面稳定等待。 */
        const val DEFAULT_SETTLE_MS = 450L

        /** 动作后验证观察的元素上限。 */
        const val VERIFY_MAX_ELEMENTS = 24

        /** 便捷：把 JSON 数组字段转成对象列表（非对象元素忽略）。 */
        fun stepObjects(value: JsonElement?): List<JsonObject> =
            (value as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()

        /** 供工具解析批量脚本的入口。 */
        fun stepsOf(arguments: String): List<JsonObject> {
            val steps = PhoneArgs.obj(arguments)["steps"]
            return stepObjects(steps)
        }
    }
}
