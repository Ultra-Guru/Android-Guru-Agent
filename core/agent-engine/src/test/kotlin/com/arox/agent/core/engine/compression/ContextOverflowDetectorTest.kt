package com.arox.agent.core.engine.compression

import com.arox.agent.core.llm.LlmException
import com.arox.agent.core.llm.runtime.ModelRuntimeException
import java.io.IOException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ContextOverflowDetector] —— 「服务端报超窗」判定（溢出恢复的触发条件）。 */
class ContextOverflowDetectorTest {

    @Test
    fun `openai style context length message is detected`() {
        val body = """{"error":{"message":"This model's maximum context length is 128000 tokens. However, you requested 130500 tokens (120000 in the messages, 10500 in the tools).","type":"invalid_request_error"}}"""
        assertTrue(ContextOverflowDetector.isOverflow(ModelRuntimeException.ModelRequestRejected("请求被拒绝 (400): $body", "p")))
    }

    @Test
    fun `overflow keyword beyond the first 200 chars is found in the http body on the cause chain`() {
        val padded = "x".repeat(400) + " context_length_exceeded "
        val rejected = ModelRuntimeException.ModelRequestRejected(
            "请求被拒绝 (400): ${padded.take(200)}",
            "p",
            LlmException.Http(400, padded)
        )
        assertTrue("message 被分类器截到 200 字——完整响应体在 cause 上", ContextOverflowDetector.isOverflow(rejected))
    }

    @Test
    fun `deep cause chain and chinese gateway messages are detected`() {
        val wrapped = RuntimeException("wrapper", IllegalStateException("prompt is too long", null))
        assertTrue(ContextOverflowDetector.isOverflow(wrapped))
        assertTrue(ContextOverflowDetector.isOverflow(RuntimeException("请求失败：上下文长度超出限制")))
        assertTrue(ContextOverflowDetector.isOverflow(RuntimeException("Input length exceeds context window of 8192")))
    }

    @Test
    fun `tool rejection, auth and network failures are not overflow`() {
        assertFalse(ContextOverflowDetector.isOverflow(RuntimeException("Invalid function name 'Read'")))
        assertFalse(ContextOverflowDetector.isOverflow(RuntimeException("tools not supported")))
        assertFalse(ContextOverflowDetector.isOverflow(LlmException.Http(401, "bad key")))
        assertFalse(ContextOverflowDetector.isOverflow(IOException("Network error")))
        assertFalse(ContextOverflowDetector.isOverflow(RuntimeException("max_tokens must be at most 4096")))
        assertFalse(ContextOverflowDetector.isOverflow(RuntimeException(null as String?)))
    }
}
