package com.arox.agent.core.tools.builtin.phone

import com.arox.agent.core.tools.AgentTool
import com.arox.agent.core.tools.ToolMetadata
import com.arox.agent.core.tools.builtin.phone.PhoneArgs.bool
import com.arox.agent.core.tools.builtin.phone.PhoneArgs.int
import com.arox.agent.core.tools.builtin.phone.PhoneArgs.long
import com.arox.agent.core.tools.builtin.phone.PhoneArgs.obj
import com.arox.agent.core.tools.builtin.phone.PhoneArgs.str
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.JsonObject

/**
 * # Phone 动作工具族（PhoneTap / PhoneSwipe / PhoneType / PhoneKey / PhoneRun）
 *
 * 单动作与批量脚本共用同一套步骤实现（[doTap] / [doSwipe] / [doType] /
 * [doKey] / [doOpen] / [doWait]）：每一步都过「总开关 → 就绪 → 安全区域」
 * 三道门，成功后旧编号立即作废并等待界面稳定。
 *
 * 超越点（相对业界同类的单步工具）：
 * - **一步一验证**：每个动作的返回体自带动作后的紧凑屏幕观察，模型不必
 *   每次「动作 → 再读屏」两轮往返；
 * - **批量脚本** `PhoneRun`：一组步骤一次调用，逐行回报并在首个失败处停下；
 * - **滚动查找**：`PhoneSwipe {find_text}` 自动翻页直到目标出现；
 * - **密码交还**：向密码框输入一律拒绝并交还用户（确定性防线，不靠提示词）。
 */

/** 步骤执行结果：[Ok] 继续，[Stop] 终止批量脚本并原样回报原因。 */
internal sealed interface StepOutcome {
    data class Ok(val line: String) : StepOutcome
    data class Stop(val line: String) : StepOutcome
}

/** 仅导航类按键不受安全区域门约束（否则会在受保护应用里「困住」）。 */
private val NAVIGATION_KEYS = setOf(PhoneKey.BACK, PhoneKey.HOME, PhoneKey.RECENTS, PhoneKey.WAKE, PhoneKey.NOTIFICATIONS)

/** 密码交还文案。 */
internal const val PASSWORD_HANDOFF =
    "PASSWORD_HANDOFF: 当前聚焦的是密码 / 验证码输入框。密码与验证码必须由用户亲自输入——" +
        "请提示用户完成这一步，然后继续。"

/** 三道门（总开关 / 就绪 / 安全区域）；返回 null = 放行。 */
internal suspend fun PhoneController.gateAction(skipZone: Boolean = false): String? =
    gateEnabled() ?: gateReady() ?: if (skipZone) null else gateZone()

/** 把步骤结果渲染成单动作工具的返回体。 */
private suspend fun PhoneController.finish(outcome: StepOutcome): String = when (outcome) {
    is StepOutcome.Stop -> outcome.line
    is StepOutcome.Ok -> verify(outcome.line)
}

internal suspend fun PhoneController.doTap(
    index: Int?,
    text: String?,
    id: String?,
    x: Int?,
    y: Int?,
    long: Boolean
): StepOutcome {
    gateEnabled()?.let { return StepOutcome.Stop(it) }
    gateReady()?.let { return StepOutcome.Stop(it) }
    val coords: IntArray = when {
        index != null -> {
            if (!session.hasFreshObservation()) {
                return StepOutcome.Stop(STALE_OBSERVATION)
            }
            val element = session.element(index)
                ?: return StepOutcome.Stop(
                    "NO_SUCH_ELEMENT: 编号 $index 不在最近一次观察里（界面可能已变化）。请重新 PhoneScreen 后再按新编号点击。"
                )
            intArrayOf(element.centerX, element.centerY)
        }
        !text.isNullOrBlank() || !id.isNullOrBlank() -> {
            if (!session.hasFreshObservation()) observe()
            val element = session.find(text, id)
                ?: return StepOutcome.Stop(
                    "ELEMENT_NOT_FOUND: 没有匹配 text=\"$text\" id=\"$id\" 的元素。" +
                        PhoneObservationCodec.NOTES_FOOTER
                )
            intArrayOf(element.centerX, element.centerY)
        }
        x != null && y != null -> intArrayOf(x, y)
        else -> return StepOutcome.Stop("BAD_ARGS: 需要 index / text / id / (x, y) 四选一。")
    }
    // 目标解析可能刚做过观察（文本 / 编号路径）：此刻按最新前台做安全区域判定
    gateZone()?.let { return StepOutcome.Stop(it) }
    val result = tap(coords[0], coords[1], long)
    if (!result.success) return StepOutcome.Stop("TAP_FAILED: ${result.message}")
    settle()
    return StepOutcome.Ok("tap (${coords[0]},${coords[1]})${if (long) " long" else ""} ok")
}

internal suspend fun PhoneController.doSwipe(
    direction: String?,
    x1: Int?, y1: Int?, x2: Int?, y2: Int?,
    distance: Int?, durationMs: Long?,
    findText: String?,
    maxSwipes: Int
): StepOutcome {
    gateAction()?.let { return StepOutcome.Stop(it) }
    val obs = session.lastObservation?.takeIf { session.hasFreshObservation() } ?: observe()
    val width = obs.width.takeIf { it > 0 } ?: DEFAULT_WIDTH
    val height = obs.height.takeIf { it > 0 } ?: DEFAULT_HEIGHT
    val dist = (distance ?: (height * 55 / 100)).coerceIn(120, height)

    fun coordsFor(dir: String): IntArray {
        val cx = width / 2
        val cy = height / 2
        return when (dir) {
            "up" -> intArrayOf(cx, cy + dist / 2, cx, cy - dist / 2)
            "down" -> intArrayOf(cx, cy - dist / 2, cx, cy + dist / 2)
            "left" -> intArrayOf(cx + dist / 2, cy, cx - dist / 2, cy)
            "right" -> intArrayOf(cx - dist / 2, cy, cx + dist / 2, cy)
            else -> intArrayOf(cx, cy + dist / 2, cx, cy - dist / 2)
        }
    }

    if (!findText.isNullOrBlank()) {
        repeat(maxSwipes.coerceIn(1, 10)) { round ->
            val current = observe()
            session.find(findText, null)?.let { found ->
                return StepOutcome.Ok("found \"$findText\" [${found.index}] after $round swipe(s)")
            }
            val c = coordsFor(direction?.lowercase() ?: "up")
            val swipeResult = swipe(c[0], c[1], c[2], c[3], durationMs ?: DEFAULT_SWIPE_MS)
            if (!swipeResult.success) return StepOutcome.Stop("SWIPE_FAILED: ${swipeResult.message}")
            settle()
        }
        return StepOutcome.Stop("NOT_FOUND: 翻了 $maxSwipes 屏仍没找到 \"$findText\"。")
    }

    val c = if (x1 != null && y1 != null && x2 != null && y2 != null) {
        intArrayOf(x1, y1, x2, y2)
    } else {
        coordsFor(direction?.lowercase() ?: "up")
    }
    val result = swipe(c[0], c[1], c[2], c[3], durationMs ?: DEFAULT_SWIPE_MS)
    if (!result.success) return StepOutcome.Stop("SWIPE_FAILED: ${result.message}")
    settle()
    return StepOutcome.Ok("swipe (${c[0]},${c[1]})->(${c[2]},${c[3]}) ok")
}

internal suspend fun PhoneController.doType(text: String, enter: Boolean, replace: Boolean): StepOutcome {
    gateAction()?.let { return StepOutcome.Stop(it) }
    // 密码防线：观察聚焦元素，password 一律交还用户（确定性，不靠模型自觉）
    val observation = observe()
    val focused = observation.elements.firstOrNull { it.focused && it.editable }
        ?: observation.elements.firstOrNull { it.focused }
    if (focused?.password == true) return StepOutcome.Stop(PASSWORD_HANDOFF)
    val result = typeText(text, replace)
    if (!result.success) return StepOutcome.Stop("TYPE_FAILED: ${result.message}")
    var note = if (focused == null) " (no focused input detected)" else ""
    if (enter) {
        val enterResult = pressKey(PhoneKey.ENTER)
        if (!enterResult.success) {
            settle()
            return StepOutcome.Stop("TEXT_ENTERED_BUT_ENTER_FAILED: ${enterResult.message}$note")
        }
        note += " +enter"
    }
    settle()
    return StepOutcome.Ok("type ${text.length} chars$note ok")
}

internal suspend fun PhoneController.doKey(key: PhoneKey, count: Int): StepOutcome {
    gateAction(skipZone = key in NAVIGATION_KEYS)?.let { return StepOutcome.Stop(it) }
    repeat(count.coerceIn(1, 10)) {
        val result = pressKey(key)
        if (!result.success) return StepOutcome.Stop("KEY_FAILED(${key.name}): ${result.message}")
        if (count > 1) delay(PRESS_GAP_MS)
    }
    settle()
    return StepOutcome.Ok("key ${key.name}${if (count > 1) " x$count" else ""} ok")
}

internal suspend fun PhoneController.doOpen(app: String): StepOutcome {
    gateEnabled()?.let { return StepOutcome.Stop(it) }
    gateReady()?.let { return StepOutcome.Stop(it) }
    return when (val result = port.openApp(app)) {
        is PhoneOpenResult.Opened -> {
            settle()
            StepOutcome.Ok("open ${result.label} (${result.packageName}) ok")
        }
        is PhoneOpenResult.NotFound -> StepOutcome.Stop("APP_NOT_FOUND: 未找到「${result.query}」。用 PhoneOpen {\"list\":true} 查看应用。")
        is PhoneOpenResult.Failed -> StepOutcome.Stop("OPEN_FAILED: ${result.reason}")
    }
}

internal suspend fun PhoneController.doWait(forText: String?, forId: String?, forApp: String?, timeoutMs: Long): StepOutcome {
    gateEnabled()?.let { return StepOutcome.Stop(it) }
    gateReady()?.let { return StepOutcome.Stop(it) }
    var waited = 0L
    while (true) {
        val observation = observe()
        val element = when {
            !forId.isNullOrBlank() -> observation.elements.firstOrNull { it.matchesId(forId) }
            !forText.isNullOrBlank() -> session.find(forText, null)
            else -> null
        }
        val appMatch = !forApp.isNullOrBlank() && observation.foregroundPackage.contains(forApp.trim(), ignoreCase = true)
        if (element != null || appMatch) {
            return StepOutcome.Ok("wait ok (${waited}ms): ${element?.let { "\"${it.label.take(24)}\" [${it.index}]" } ?: observation.foregroundPackage}")
        }
        if (waited >= timeoutMs) return StepOutcome.Stop("WAIT_TIMEOUT: ${timeoutMs}ms 内未出现 text=$forText id=$forId app=$forApp。")
        delay(WAIT_POLL_MS)
        waited += WAIT_POLL_MS
    }
}

/** 点击：按编号 / 文本 / id / 坐标；返回体自带动作后的紧凑观察。 */
class PhoneTapTool(private val controller: PhoneController) : AgentTool {
    override val id = "PhoneTap"
    override val name = "Phone Tap"
    override val description = """
        Tap (or long-press) an element by index from the latest PhoneScreen, by text / resource id, or by coordinates. Returns the tap result plus a compact screen observation so you can verify in one call.
        Args (choose one target): index (int), text (string), id (string), x + y (int), long (boolean).
        Protected apps (payments / banking / system settings) are observe-only by policy — hand those steps to the user.
    """.trimIndent()
    override val parametersSchema = """
        {
            "type": "object",
            "properties": {
                "index": {"type": "integer", "description": "Element index from the latest PhoneScreen"},
                "text": {"type": "string", "description": "Tap the element whose text/description matches"},
                "id": {"type": "string", "description": "Tap the element with this resource id"},
                "x": {"type": "integer"}, "y": {"type": "integer"},
                "long": {"type": "boolean", "description": "Long press (default false)"}
            }
        }
    """.trimIndent()
    override val metadata: ToolMetadata = phoneActionMeta(id, "tap", "click")

    override suspend fun execute(arguments: String): String {
        val args = obj(arguments)
        val outcome = controller.doTap(
            index = args.int("index"), text = args.str("text"), id = args.str("id"),
            x = args.int("x"), y = args.int("y"), long = args.bool("long") ?: false
        )
        return controller.finish(outcome)
    }
}

/** 滑动 / 翻页 / 滚动查找。 */
class PhoneSwipeTool(private val controller: PhoneController) : AgentTool {
    override val id = "PhoneSwipe"
    override val name = "Phone Swipe"
    override val description = """
        Swipe by direction (up/down/left/right — finger movement direction) or by coordinates, or scroll until an element appears (find_text).
        Args: direction (string), distance (int px, default 55% of screen height), duration_ms (int, default 300), x1,y1,x2,y2 (int), find_text (string), max_swipes (int, default 5).
    """.trimIndent()
    override val parametersSchema = """
        {
            "type": "object",
            "properties": {
                "direction": {"type": "string", "enum": ["up","down","left","right"]},
                "distance": {"type": "integer"}, "duration_ms": {"type": "integer"},
                "x1": {"type": "integer"}, "y1": {"type": "integer"}, "x2": {"type": "integer"}, "y2": {"type": "integer"},
                "find_text": {"type": "string"}, "max_swipes": {"type": "integer"}
            }
        }
    """.trimIndent()
    override val metadata: ToolMetadata = phoneActionMeta(id, "swipe", "scroll")

    override suspend fun execute(arguments: String): String {
        val args = obj(arguments)
        val outcome = controller.doSwipe(
            direction = args.str("direction"),
            x1 = args.int("x1"), y1 = args.int("y1"), x2 = args.int("x2"), y2 = args.int("y2"),
            distance = args.int("distance"), durationMs = args.long("duration_ms"),
            findText = args.str("find_text"), maxSwipes = args.int("max_swipes") ?: 5
        )
        return controller.finish(outcome)
    }
}

/** 文本输入（ACTION_SET_TEXT 优先，回落 input text；密码框一律交还用户）。 */
class PhoneTypeTool(private val controller: PhoneController) : AgentTool {
    override val id = "PhoneType"
    override val name = "Phone Type"
    override val description = """
        Type text into the focused input field (tap the field first with PhoneTap). Refuses password / verification-code fields and hands them to the user.
        Args: text (string, required), enter (boolean — press Enter afterwards), replace (boolean — replace the whole field instead of appending).
    """.trimIndent()
    override val parametersSchema = """
        {
            "type": "object",
            "properties": {
                "text": {"type": "string"}, "enter": {"type": "boolean"}, "replace": {"type": "boolean"}
            },
            "required": ["text"]
        }
    """.trimIndent()
    override val metadata: ToolMetadata = phoneActionMeta(id, "type", "input", "text")

    override suspend fun execute(arguments: String): String {
        val args = obj(arguments)
        val text = args.str("text") ?: return "BAD_ARGS: 需要 text。"
        val outcome = controller.doType(text, enter = args.bool("enter") ?: false, replace = args.bool("replace") ?: false)
        return controller.finish(outcome)
    }
}

/** 系统按键。 */
class PhoneKeyTool(private val controller: PhoneController) : AgentTool {
    override val id = "PhoneKey"
    override val name = "Phone Key"
    override val description = """
        Press a system key: BACK, HOME, RECENTS, ENTER, DELETE, TAB, ESCAPE, NOTIFICATIONS, WAKE, VOLUME_UP, VOLUME_DOWN.
        Args: key (string, required), count (int, default 1, max 10).
    """.trimIndent()
    override val parametersSchema = """
        {
            "type": "object",
            "properties": {"key": {"type": "string"}, "count": {"type": "integer"}},
            "required": ["key"]
        }
    """.trimIndent()
    override val metadata: ToolMetadata = phoneActionMeta(id, "key", "back", "home")

    override suspend fun execute(arguments: String): String {
        val args = obj(arguments)
        val key = PhoneKey.fromName(args.str("key")) ?: return "BAD_ARGS: 未知按键 \"${args.str("key")}\"。可选：${PhoneKey.entries.joinToString(", ") { it.name }}"
        val outcome = controller.doKey(key, count = args.int("count") ?: 1)
        return controller.finish(outcome)
    }
}

/** 批量脚本：一组步骤一次调用，逐行回报，首个失败处停下。 */
class PhoneRunTool(private val controller: PhoneController) : AgentTool {
    override val id = "PhoneRun"
    override val name = "Phone Run"
    override val description = """
        Run a batch of phone steps in one call (fewer round trips). Each step: {"action": "tap|swipe|type|key|open|wait|screen|settle", ...params}.
        Params match the single-step tools (tap: index/text/id/x/y/long; swipe: direction/distance/find_text; type: text/enter/replace; key: key/count; open: app; wait: for_text/for_id/for_app/timeout_ms).
        Indexes are only valid right after a "screen" step (or as the first step after PhoneScreen). Stops at the first failure and reports every step.
        Args: steps (array of objects, 1..20).
    """.trimIndent()
    override val parametersSchema = """
        {
            "type": "object",
            "properties": {
                "steps": {"type": "array", "items": {"type": "object"}, "description": "1..20 steps, each with an \"action\" field"}
            },
            "required": ["steps"]
        }
    """.trimIndent()
    override val metadata: ToolMetadata = phoneActionMeta(id, "batch", "script")

    override suspend fun execute(arguments: String): String {
        val steps = PhoneController.stepsOf(arguments)
        if (steps.isEmpty()) return "BAD_ARGS: steps 需要至少一个步骤对象。"
        if (steps.size > MAX_STEPS) return "BAD_ARGS: 单次最多 $MAX_STEPS 步（当前 ${steps.size}）。"
        controller.gateEnabled()?.let { return it }
        val lines = mutableListOf<String>()
        for ((i, step) in steps.withIndex()) {
            val action = step["action"]?.let { (it as? JsonPrimitive)?.content?.lowercase() }
                ?: "tap"
            val outcome = runStep(step, action)
            val prefix = "${i + 1} $action:"
            when (outcome) {
                is StepOutcome.Ok -> lines += "$prefix ${outcome.line}"
                is StepOutcome.Stop -> {
                    lines += "$prefix STOPPED — ${outcome.line}"
                    return "Batch ${steps.size} steps:\n" + lines.joinToString("\n") + "\nNow: " + controller.observeCompact()
                }
            }
        }
        return "Batch ${steps.size} steps:\n" + lines.joinToString("\n") + "\nNow: " + controller.observeCompact()
    }

    private suspend fun runStep(step: JsonObject, action: String): StepOutcome {
        fun s(k: String) = (step[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: (step[k] as? JsonPrimitive)?.content
        fun i(k: String) = (step[k] as? JsonPrimitive)?.intOrNull
        fun b(k: String) = (step[k] as? JsonPrimitive)?.booleanOrNull
        fun l(k: String) = i(k)?.toLong()
        return when (action) {
            "tap" -> controller.doTap(i("index"), s("text"), s("id"), i("x"), i("y"), b("long") ?: false)
            "swipe" -> controller.doSwipe(s("direction"), i("x1"), i("y1"), i("x2"), i("y2"), i("distance"), l("duration_ms"), s("find_text"), i("max_swipes") ?: 5)
            "type" -> {
                val text = s("text") ?: return StepOutcome.Stop("BAD_ARGS: type 步骤需要 text。")
                controller.doType(text, b("enter") ?: false, b("replace") ?: false)
            }
            "key" -> {
                val key = PhoneKey.fromName(s("key")) ?: return StepOutcome.Stop("BAD_ARGS: 未知按键 \"${s("key")}\"。")
                controller.doKey(key, i("count") ?: 1)
            }
            "open" -> {
                val app = s("app") ?: return StepOutcome.Stop("BAD_ARGS: open 步骤需要 app。")
                controller.doOpen(app)
            }
            "wait" -> controller.doWait(s("for_text"), s("for_id"), s("for_app"), l("timeout_ms") ?: 5_000L)
            "screen" -> {
                controller.observe()
                StepOutcome.Ok("screen observed")
            }
            "settle" -> {
                controller.settle()
                StepOutcome.Ok("settled")
            }
            else -> StepOutcome.Stop("BAD_ARGS: 未知 action \"$action\"。可选 tap / swipe / type / key / open / wait / screen / settle。")
        }
    }

    private companion object {
        const val MAX_STEPS = 20
    }
}

private fun phoneActionMeta(id: String, vararg tags: String): ToolMetadata = ToolMetadata.meta(id) {
    category(com.arox.agent.core.tools.ToolCategory.UI)
    risk(com.arox.agent.core.tools.ToolRisk.MEDIUM)
    annotations(com.arox.agent.core.tools.ToolAnnotations.mutating())
    tag("phone", *tags)
}

private const val STALE_OBSERVATION =
    "STALE_OBSERVATION: 没有可用的屏幕观察（上次观察已过期或从未观察）。先调用 PhoneScreen 拿到编号。"
private const val DEFAULT_WIDTH = 1080
private const val DEFAULT_HEIGHT = 2400
private const val DEFAULT_SWIPE_MS = 300L
private const val PRESS_GAP_MS = 120L
private const val WAIT_POLL_MS = 500L
