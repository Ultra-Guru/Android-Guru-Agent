package com.arox.agent.core.engine.orchestrator

import com.arox.agent.core.tools.ToolErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 结构化错误码优先分类（Spec 2.2 B2：失败分解唯一输入 = 统一错误表）。
 *
 * 覆盖：slug 提取（下划线换空格的渲染格式）、结构化优先于启发式、
 * timeout flag 仍最高、未知前缀落回启发式、限流守卫不受影响。
 */
class FailureClassifierStructuredCodeTest {

    private val classifier = FailureClassifier()

    private fun failure(message: String?, timedOut: Boolean = false, exception: Throwable? = null) =
        ToolFailure(toolName = "t", callId = "c", errorMessage = message ?: "", timedOut = timedOut, exception = exception)

    @Test
    fun `structured slugs are extracted from the rendered tool result format`() {
        // ToolResult.render："Error: <slug 下划线换空格>: message"。
        // 下列结果只有 slug 被成功提取才可能产生（启发式对同文案给出不同类，
        // 见 `structured code wins over conflicting transient words`）。
        assertEquals(FailureClass.PERMISSION, classifier.classify(failure("Error: permission denied: user denied")))
        assertEquals(FailureClass.TIMEOUT, classifier.classify(failure("Error: timeout: deadline exceeded")))
        assertEquals(FailureClass.FATAL, classifier.classify(failure("Error: missing argument: missing required argument 'path' (argument 'path')")))
        // 非 slug 前缀（自由文本 / 空文案）不得命中结构化路径：
        assertEquals(FailureClass.PERMISSION, classifier.classify(failure("Error: 权限不足，无法执行。Shizuku 未授权")))
        assertEquals(FailureClass.FATAL, classifier.classify(failure("Error: ")))
    }

    @Test
    fun `structured codes classify deterministically through the unified taxonomy`() {
        // 参数类 → SCHEMA_REJECTED → FATAL（重放同一调用必然同样失败）
        assertEquals(FailureClass.FATAL, classifier.classify(failure("Error: invalid json: bad payload")))
        assertEquals(FailureClass.FATAL, classifier.classify(failure("Error: invalid argument: value must be boolean")))
        // 权限类 → CONSENT_REQUIRED / CAPABILITY_LOST → PERMISSION
        assertEquals(FailureClass.PERMISSION, classifier.classify(failure("Error: permission denied: user denied")))
        assertEquals(FailureClass.PERMISSION, classifier.classify(failure("Error: sandbox violation: path traversal")))
        // 工具自身超时 → TIMEOUT（保留阶梯 extraTimeoutRetries 语义）
        assertEquals(FailureClass.TIMEOUT, classifier.classify(failure("Error: timeout: deadline exceeded")))
        // not found 是工具声明的确定性失败 → FATAL（自由文本 "host not found" 仍走启发式）
        assertEquals(FailureClass.FATAL, classifier.classify(failure("Error: not found: no such entry")))
        // cancelled → BUDGET_EXHAUSTED → FATAL（取消绝不重放）
        assertEquals(FailureClass.FATAL, classifier.classify(failure("Error: cancelled: aborted by user")))
        // execution_failed → CODE_ERROR → FATAL
        assertEquals(FailureClass.FATAL, classifier.classify(failure("Error: execution failed: crash")))
    }

    @Test
    fun `structured code wins over conflicting transient words in the message`() {
        // 文案里带 network/503 等瞬时词，但结构化码是 invalid_json —— 工具说了算
        assertEquals(
            FailureClass.FATAL,
            classifier.classify(failure("Error: invalid json: network hiccup produced 503 busy output")),
        )
        // 反向：结构化码是 timeout，即便文案像权限问题也按超时处理
        assertEquals(
            FailureClass.TIMEOUT,
            classifier.classify(failure("Error: timeout: permission check timed out with 403")),
        )
    }

    @Test
    fun `orchestrator timeout flag still outranks the structured code`() {
        assertEquals(
            FailureClass.TIMEOUT,
            classifier.classify(failure("Error: invalid json: killed", timedOut = true)),
        )
    }

    @Test
    fun `non structured messages keep the heuristic behaviour unchanged`() {
        assertEquals(FailureClass.TRANSIENT, classifier.classify(failure("Error: network unavailable")))
        assertEquals(FailureClass.TRANSIENT, classifier.classify(failure("Connection reset by peer")))
        assertEquals(FailureClass.FATAL, classifier.classify(failure("Error: rate limited: too many requests in this window")))
        assertEquals(FailureClass.PERMISSION, classifier.classify(failure("Shizuku not granted")))
        // 自由文本的 "host not found" 不被确定性词表强制 FATAL（真机 P1 刻意排除项）：
        // 带网络词的 DNS 故障仍是 TRANSIENT；裸文本无任何词命中时按默认 FATAL。
        assertEquals(FailureClass.TRANSIENT, classifier.classify(failure("dns lookup failed: host not found (network unreachable)")))
        assertEquals(FailureClass.FATAL, classifier.classify(failure("host not found: api.example.com")))
    }

    @Test
    fun `every tool error code maps to a non transient legacy class except timeout`() {
        // 统一表全量巡检：除 TIMEOUT 外，没有任何结构化错误码会触发盲重试 ——
        // retryableWithBetterArgs 的语义是「模型改参数后可成功」，由 FATAL 回灌 LLM 实现。
        for (code in ToolErrorCode.entries) {
            val classified = classifier.classify(failure("Error: " + code.slug.replace('_', ' ') + ": x"))
            when (code) {
                ToolErrorCode.TIMEOUT -> assertEquals(FailureClass.TIMEOUT, classified)
                else -> assertEquals("code " + code.slug, true, classified == FailureClass.FATAL || classified == FailureClass.PERMISSION)
            }
        }
    }
}
