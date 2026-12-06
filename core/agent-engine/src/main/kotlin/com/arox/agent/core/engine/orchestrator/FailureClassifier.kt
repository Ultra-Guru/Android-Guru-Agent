package com.arox.agent.core.engine.orchestrator

import com.arox.agent.core.engine.kernel.ReasonCodeBridge
import com.arox.agent.core.tools.ToolErrorCode

/**
 * A68.2 — Failure classification.
 *
 * Classifies a failed tool call into a [FailureClass] so the retry policy
 * (see [RetryPolicy]) and the recovery planner can react appropriately:
 *
 * - [TRANSIENT] — likely to succeed on retry (network blips, 5xx, 429,
 *   connection reset, "temporarily unavailable").
 * - [TIMEOUT] — the tool exceeded its per-tool deadline. Often worth one
 *   bounded retry (a cold start / one-off stall), but not worth hammering.
 * - [PERMISSION] — the action was denied (privilege gate, Shizuku not
 *   granted, a11y disabled, file EACCES). Retrying the *same* call can
 *   never succeed; the correct reaction is to surface the reason to the
 *   LLM (or the user), not to retry.
 * - [FATAL] — deterministic failure (invalid arguments, JSON parse error,
 *   unknown tool, assertion-like errors). Retrying the same call is
 *   pointless; feed the error back to the LLM so it can change approach.
 *
 * Classification is heuristic (message + exception-type pattern matching).
 * It never throws — an unclassifiable failure is [FATAL] by default, which
 * is the conservative "don't retry, let the LLM replan" behaviour.
 */
enum class FailureClass {
    TRANSIENT,
    TIMEOUT,
    PERMISSION,
    FATAL
}

/** Everything the classifier needs about one failed attempt. */
data class ToolFailure(
    val toolName: String,
    val callId: String,
    /** Human-readable error text (message from ToolStreamEvent.Error, or exception message). */
    val errorMessage: String,
    /** True when the attempt was killed by the orchestrator's per-tool withTimeout. */
    val timedOut: Boolean = false,
    /** The exception thrown by the executor, if any (Error events have none). */
    val exception: Throwable? = null
)

/**
 * Heuristic failure classifier.
 *
 * Pure Kotlin, side-effect free — trivially unit-testable.
 */
class FailureClassifier {

    /**
     * Classify [failure] into a [FailureClass].
     *
     * Order of precedence:
     * 1. Timeout flag ([ToolFailure.timedOut] / TimeoutCancellationException) → [FailureClass.TIMEOUT]
     * 2. **结构化错误码（Spec 2.2 B2：失败分解唯一输入 = 统一错误表）**：
     *    [ToolResult.render] 产出的 `"Error: <slug>: …"` 前缀是工具自己声明的
     *    结构化事实 —— 命中已知 [ToolErrorCode] slug 即经 `ErrorTaxonomy`
     *    归并到 CauseCode 后取确定性 [FailureClass]（`timeout` slug 直接
     *    TIMEOUT，保留阶梯的 extraTimeoutRetries 语义）。比词表启发式精确：
     *    工具说 `not found` 是确定性失败，而自由文本里的 "host not found"
     *    仍可能是瞬时 DNS 故障（见第 5 步的刻意排除）。
     * 3. Permission-ish exception types → [FailureClass.PERMISSION]
     * 4. Permission-ish message patterns → [FailureClass.PERMISSION]
     * 5. **Rate-limit guard (P2 修复) → [FailureClass.FATAL]**：本应用
     *    执行器自身的限流拒绝（"Error: rate limited: …"）不重试 ——
     *    引擎退避上限 30s < 限流窗口 60s，重放同一调用只会再撞一次
     *    限流白烧预算；文案已要求模型换路/等冷却。
     * 6. Transient message patterns → [FailureClass.TRANSIENT]
     * 7. Transient-ish exception types (IOException family) → [FailureClass.TRANSIENT]
     * 8. Anything else → [FailureClass.FATAL]
     */
    fun classify(failure: ToolFailure): FailureClass {
        // 1. Timeout — explicit flag wins (set by the orchestrator's withTimeout catch),
        //    exception type as fallback (classifier may be used standalone in tests).
        if (failure.timedOut || failure.exception is kotlinx.coroutines.TimeoutCancellationException) {
            return FailureClass.TIMEOUT
        }

        // 2. 结构化错误码优先（Spec 2.2 B2）：工具在 ToolResult 里声明的
        //    错误码是权威事实；命中即确定性分类，启发式只作兜底。
        structuredErrorCode(failure)?.let { code ->
            if (code == ToolErrorCode.TIMEOUT) return FailureClass.TIMEOUT
            return ReasonCodeBridge.toFailureClass(ReasonCodeBridge.toCause(code))
        }

        // 2b. DCP 结构化结果码（Spec 2.2 §4.4 落地映射）：DeviceOps 的失败以
        //     JSON `"error":"<CODE>"` 形态出现（不经 ToolResult.render 前缀），
        //     命中统一表 DCP 词汇即确定性分类 —— 同意 / 陈旧 token / 渠道
        //     拒绝都不是瞬时故障，绝不进重试阶梯。
        dcpErrorCode(failure)?.let { code ->
            return ReasonCodeBridge.toFailureClass(ReasonCodeBridge.toCause(code))
        }

        // 3. Permission exception types (AccessControlException is a
        //    SecurityException subclass — one check covers both).
        val exception = failure.exception
        if (exception is SecurityException) {
            return FailureClass.PERMISSION
        }

        // 4–7. Message / exception-type heuristics (case-insensitive)
        val message = buildString {
            append(failure.errorMessage)
            exception?.let { append(" | ").append(it::class.java.simpleName) }
        }.lowercase()

        // 5. Rate-limit guard（先于 transient 匹配）—— 见方法 KDoc。
        if (RATE_LIMIT_GUARD_PATTERNS.any { message.contains(it) }) return FailureClass.FATAL

        if (PERMISSION_PATTERNS.any { message.contains(it) }) return FailureClass.PERMISSION

        // 真机 P1 修复：确定性失败先于瞬时词表 —— 旧实现纯子串分类，`Read` 报
        // 「文件不存在：…/network_config.kt」/ grep 结果含 "503" / 构建日志含
        // "busy" 都被判 TRANSIENT，同一调用按阶梯盲重试 7 次（含写类工具二次
        // 副作用，累计 5 分钟纯等待）。确定性错误（参数非法 / 文件不存在 /
        // 未知工具 / JSON 畸形 / 命令不存在）重放必然同样失败 → FATAL 不重试。
        if (DETERMINISTIC_PATTERNS.any { message.contains(it) }) return FailureClass.FATAL

        if (TRANSIENT_PATTERNS.any { message.contains(it) }) return FailureClass.TRANSIENT

        if (exception is java.io.IOException) return FailureClass.TRANSIENT

        return FailureClass.FATAL
    }

    /**
     * 从失败文案里提取结构化错误码：[com.arox.agent.core.tools.ToolResult.render]
     * 的固定格式是 `"Error: <slug(下划线换空格)>: <message>…"`。只认已知 slug
     * （防止 "Error: 权限不足…" 之类自由文本误命中）；非该格式返回 null 落回启发式。
     */
    internal fun structuredErrorCode(failure: ToolFailure): ToolErrorCode? {
        val message = failure.errorMessage.trim()
        if (!message.startsWith("Error:", ignoreCase = true)) return null
        val token = message.removePrefix("Error:").trim().substringBefore(':').trim()
        if (token.isEmpty() || token.length > 40) return null
        val normalized = token.replace(' ', '_')
        return ToolErrorCode.entries.firstOrNull { it.slug == normalized }
    }

    /**
     * 从失败文本里提取 DCP 结果码（[com.arox.agent.core.engine.kernel.DcpResultCodes.errorOf]）：
     * 只认统一表已登记的码，防任意 JSON 字段误读。
     */
    internal fun dcpErrorCode(failure: ToolFailure): String? =
        com.arox.agent.core.engine.kernel.DcpResultCodes.errorOf(failure.errorMessage)

    companion object {
        /**
         * 确定性失败签名（小写）：重放同一调用必然再次失败，任何瞬时词
         * （network / timeout / busy / 503 …）出现在其文案里都不该触发重试。
         * 刻意**不含**裸 "not found"：DNS 的 "host not found" 仍是瞬时故障。
         */
        internal val DETERMINISTIC_PATTERNS = listOf(
            "invalid argument", "invalid parameter", "illegal argument", "illegalargumentexception",
            "no such file", "file not found", "does not exist",
            "unknown tool", "tool not found", "unknown option", "unknown command",
            "command not found", "unsupported action", "not supported",
            "invalid json", "malformed", "parse error", "jsondecodingexception",
            "schema validation", "validation failed", "missing required",
            "bad request", "exit=127", "exit code 127"
        )

        /**
         * Substrings (already lowercased) that indicate a retryable,
         * transient failure. Tuned for the Android/Agent context:
         * network stacks (OkHttp), LLM providers (429/503), binder hiccups.
         */
        internal val TRANSIENT_PATTERNS = listOf(
            // network
            "network", "connection reset", "connection refused", "connection closed",
            "broken pipe", "econnreset", "econnrefused", "ehostunreach", "enetunreach",
            "socket timeout", "timed out", "timeout", "temporary failure", "temporarily unavailable",
            "try again", "eagain",
            // HTTP-ish transient statuses
            "429", "too many requests", "502", "bad gateway", "503", "service unavailable",
            "504", "gateway timeout",
            // runtime hiccups
            "eintr", "interrupted", "rate limit", "rate-limit", "overloaded", "busy"
        )

        /** Substrings indicating the call was DENIED — retrying cannot help. */
        internal val PERMISSION_PATTERNS = listOf(
            "permission denied", "permission", "eacces", "eperm",
            "unauthorized", "401", "403", "forbidden", "access denied",
            "not granted", "shizuku", "privilege", "securityexception"
        )

        /**
         * P2 修复（限流守卫）：本应用执行器的限流拒绝签名 —— 与
         * EnhancedToolExecutor.rateLimitMessage 同源。命中即 FATAL：
         * 重放同一调用只会再撞限流（引擎退避上限 30s < 窗口 60s）。
         * 精确到 "error: rate limited" 前缀，避免误伤外部 API 的
         * "rate limit exceeded"（那类是 TRANSIENT，值得退避重试）。
         */
        internal val RATE_LIMIT_GUARD_PATTERNS = listOf(
            "error: rate limited"
        )
    }
}
