package com.arox.agent.core.mcode.repair

import com.arox.agent.core.mcode.contract.ValidatorResult

/**
 * ErrorSignature（卷02 A2-15 / 卷03 A3-8）：`error_signature = normalize(error_kind + 首个错误行)`。
 *
 * 归一化只做确定性的「去抖动」：去行号波动、去绝对路径、去时间戳 / epoch、去随机 id（uuid / hex / digest / pid）、
 * 折叠空白。由执行器结构化回执计算，**不由模型归纳**；同一类故障的两次发生必须得到同一签名，
 * 否则 RepairBudget 的「同签名连续 3 次」就无法成立。
 *
 * 规则顺序有意为之：行号先于路径（`ui.xml:142:7` 的扩展名是行号规则的前锚点），
 * 时间戳先于裸 hex（13 位 epoch 也是 hex 字符），占位符本身短于 hex 令牌阈值、不会被二次改写。
 */
object ErrorSignature {

    const val UNKNOWN_KIND: String = "UNKNOWN"

    // ── 行号 ───────────────────────────────────────────────────────────────────────
    private val LINE_RANGE = Regex("""(?i)\blines?\s*#?\s*\d+\s*(?:-|~|\x{2026}|to)\s*\d+""")
    private val LINE_SINGLE = Regex("""(?i)\bline\s*#?\s*\d+""")
    private val FILE_LINE = Regex("""(?<=\.[A-Za-z0-9]{1,6}):\d+(?::\d+)?\b""")
    private val COLON_LINE = Regex("""(?<!\d):\d+:(?!\d)""")
    // ── 路径 ───────────────────────────────────────────────────────────────────────
    private val URI = Regex("""(?i)\b[a-z][a-z0-9+.\-]*://[^\s"'<>]+""")
    private val WINDOWS_PATH = Regex("""(?i)\b[a-z]:\\(?:[^\\/:*?"<>|\r\n]+\\)*[^\\/:*?"<>|\r\n]*""")
    private val UNIX_PATH = Regex("""(?<![\w/])/(?:\.?[\w@+\-]+(?:\.[\w@+\-]+)*/)*\.?[\w@+\-]+(?:\.[\w@+\-]+)*""")
    // ── 时间 ───────────────────────────────────────────────────────────────────────
    private val ISO_TIMESTAMP = Regex("""\b\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}:\d{2}(?:[.,]\d{1,9})?(?:Z|[+\-]\d{2}:?\d{2})?\b""")
    private val LOGCAT_TIMESTAMP = Regex("""\b\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}\b""")
    private val CLOCK_TIME = Regex("""\b\d{2}:\d{2}:\d{2}(?:[.,]\d{1,3})?\b""")
    private val EPOCH_MILLIS = Regex("""\b\d{13}\b""")
    // ── 随机 id ────────────────────────────────────────────────────────────────────
    private val UUID = Regex("""(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b""")
    private val DIGEST = Regex("""(?i)\b(?:sha256|sha1|md5):[0-9a-f]{32,}\b""")
    private val HEX_PREFIXED = Regex("""(?i)\b0x[0-9a-f]+\b""")
    private val HEX_TOKEN = Regex("""(?i)\b[0-9a-f]{8,}\b""")
    private val PID_IN_PARENS = Regex("""(?<=[A-Za-z0-9_$])\(\s*\d{1,7}\)""")
    private val WHITESPACE = Regex("""\s+""")

    /** `KIND|normalized`；kind 为空记 `UNKNOWN`，首行为空记 `KIND|`。 */
    fun normalize(errorKind: String?, firstLine: String?): String {
        val kind = errorKind?.trim().orEmpty().replace('|', '/').ifEmpty { UNKNOWN_KIND }
        return kind + "|" + sanitize(firstLine)
    }

    /** 文本中第一个非空行（已 trim）；无则 null。 */
    fun firstLine(text: String?): String? =
        text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()

    /** 验证器输出中未通过的验证器名集合（A2-15 `failing_set`）。 */
    fun failingSet(validatorResults: List<ValidatorResult>): Set<String> =
        validatorResults.filter { !it.passed }.mapTo(LinkedHashSet()) { it.verifier }

    /** 签名的归一化部分：去行号 / 路径 / 时间 / id，再折叠空白。 */
    fun sanitize(text: String?): String {
        if (text == null) return ""
        var out = text
        out = LINE_RANGE.replace(out, "line <line>")
        out = LINE_SINGLE.replace(out, "line <line>")
        out = FILE_LINE.replace(out, ":<line>")
        out = COLON_LINE.replace(out, ":<line>:")
        out = URI.replace(out, "<uri>")
        out = WINDOWS_PATH.replace(out, "<path>")
        out = UNIX_PATH.replace(out, "<path>")
        out = ISO_TIMESTAMP.replace(out, "<ts>")
        out = LOGCAT_TIMESTAMP.replace(out, "<ts>")
        out = CLOCK_TIME.replace(out, "<ts>")
        out = EPOCH_MILLIS.replace(out, "<epoch_ms>")
        out = UUID.replace(out, "<uuid>")
        out = DIGEST.replace(out, "<digest>")
        out = HEX_PREFIXED.replace(out, "<hex>")
        out = HEX_TOKEN.replace(out, "<hex>")
        out = PID_IN_PARENS.replace(out, "(<pid>)")
        return WHITESPACE.replace(out, " ").trim()
    }
}
