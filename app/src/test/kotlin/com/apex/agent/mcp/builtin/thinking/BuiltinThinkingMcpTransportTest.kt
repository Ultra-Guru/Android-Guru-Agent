package com.apex.agent.mcp.builtin.thinking

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置顺序思考 MCP transport 的收束语义回归。
 *
 * totalThoughts 是模型的**计划**（任务书明确允许中途调整），收束消息的步数
 * 必须用链上**实际条数**（ThoughtChain.size，与上方编号列表同源）——旧实现
 * 用最后一次调用声明的 totalThoughts，模型先声明 5 步实际只收 3 条（或先少
 * 后多）时，「共 5 步」与 3 条列表自相矛盾，摘要原样写进对话上下文（模型
 * 看到错误的事实链）。
 */
class BuiltinThinkingMcpTransportTest {

    private fun callArgs(thought: String, number: Int, total: Int, next: Boolean): String =
        """{"method":"tools/call","params":{"name":"sequentialthinking","arguments":{"thought":"$thought","nextThoughtRequired":$next,"thoughtNumber":$number,"totalThoughts":$total}}}"""

    /** tools/call 的 text 结果文本（content[0].text）。 */
    private fun resultText(response: JsonObject): String =
        response["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content

    @Test
    fun `final summary counts recorded thoughts not declared total`() = runBlocking {
        val transport = BuiltinThinkingMcpTransport()
        val first = transport.send(1, callArgs("step one", 1, 5, true))
        val second = transport.send(2, callArgs("step two", 2, 5, true))
        val final = transport.send(3, callArgs("final step", 3, 5, false))
        transport.close()
        assertEquals("前两条记录应正常应答", "思考 1/5 已记录。\n请继续提供下一条思考。", resultText(first!!))
        // 模型中途改口 totalThoughts=5 但只收 3 条：收束计数必须等于链上条数。
        val text = resultText(final!!)
        assertTrue("收束应以实际条数计步：$text", text.contains("共 3 步"))
        assertTrue("编号列表应含全部三条：$text", text.contains("1. step one") && text.contains("3. final step"))
    }

    @Test
    fun `revised entry is replaced in place and counted once`() = runBlocking {
        val transport = BuiltinThinkingMcpTransport()
        transport.send(1, callArgs("draft", 1, 2, true))
        val revised = transport.send(2, callArgs("revised", 1, 2, false))
        transport.close()
        val text = resultText(revised!!)
        assertTrue("修订应附注：$text", text.contains("该条为修订"))
        assertTrue("修订不增加计数：$text", text.contains("共 1 步"))
    }

    @Test
    fun `invalid arguments surface as isError text result`() = runBlocking {
        val transport = BuiltinThinkingMcpTransport()
        val response = transport.send(
            1,
            """{"method":"tools/call","params":{"name":"sequentialthinking","arguments":{}}}"""
        )
        transport.close()
        val result = response!!["result"]!!.jsonObject
        assertEquals("缺参应以 isError 文本结果返回（而非抛异常炸掉 JSON-RPC 会话）", true, result["isError"]!!.jsonPrimitive.booleanOrNull)
        assertTrue(resultText(response).contains("需要参数 thought"))
    }
}
