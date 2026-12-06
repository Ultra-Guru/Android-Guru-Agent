package com.arox.agent.core.engine.kernel

import com.arox.agent.core.mcode.error.ErrorTaxonomy

/**
 * DCP 结构化结果码提取（Spec 2.2 修订 §4.4 落地映射 + B2：DCP 的 11 个结果码归并进统一错误表）。
 *
 * `DeviceOps` 工具的输出是 JSON（`{"ok":false,…,"error":"STALE_CONFIRM_TOKEN",…}`），既不走
 * `ToolResult.render` 的 `Error: <slug>:` 前缀，也没有流式 Error 事件 —— 旧的成败判定（`Error` 前缀 /
 * exitCode）会把 DCP 的结构化失败当成成功。本提取器只认 `ErrorTaxonomy.DCP` 已登记的码：
 * 未知大写码不是 DCP 语义（防把任意 JSON 字段误读成设备控制面错误），返回 null 落回既有启发式。
 */
object DcpResultCodes {

    // AGENTS.md 陷阱 #6：raw string 不与引号相邻 —— 引号一律写 \u0022（regex 自己解释），杜绝四引号吞引号。
    private val errorField = Regex("""\u0022(?:error|error_code)\u0022\s*:\s*\u0022([A-Z][A-Z0-9_]{2,40})\u0022""")

    /** 已知 DCP 结果码集合（与 [ErrorTaxonomy.DCP] 同源，不另抄一份语义）。 */
    val knownCodes: Set<String> = ErrorTaxonomy.DCP.keys

    /**
     * 从工具输出里提取 DCP 结果码：输出含 `"error":"<CODE>"`（或 `error_code`）且 CODE 在统一表内。
     * 只扫前 [SCAN_LIMIT] 个字符 —— DCP 的错误输出短且错误字段总在顶层。
     */
    fun errorOf(output: String): String? {
        if (!output.contains("\"") || output.length > SCAN_HARD_LIMIT) return null
        val window = if (output.length <= SCAN_LIMIT) output else output.substring(0, SCAN_LIMIT)
        for (match in errorField.findAll(window)) {
            val code = match.groupValues[1]
            if (code in knownCodes) return code
        }
        return null
    }

    private const val SCAN_LIMIT: Int = 2_048
    private const val SCAN_HARD_LIMIT: Int = 512_000
}
