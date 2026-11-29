package com.apex.agent.core.tools.builtin

import com.apex.agent.core.tools.AgentTool
import com.apex.agent.core.tools.StructuredAgentTool
import com.apex.agent.core.tools.ToolErrorCode
import com.apex.agent.core.tools.ToolResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * JUnit4 tests for the first wave of Tool System v2 builtins:
 * [TextDiffTool] and [FileHashTool].
 *
 * Conventions (mirroring DefaultToolExecutorStreamingTest):
 * - JUnit4 (`org.junit.Test` / `org.junit.Assert`);
 * - `runTest { }` because `AgentTool.execute` is suspend;
 * - success cases assert on the v1 rendered string protocol, failures assert
 *   `Error:`-prefixed output *and* the structured error code / field through
 *   [StructuredAgentTool.executeStructured].
 *
 * Determinism: the FileHash sandbox is a fresh temp directory per test.
 *
 * #589：JsonPathLegacy / RegexExtractLegacy / RegexReplaceLegacy / datetime /
 * UuidGenerateLegacy 的用例已随旧工具类删除 —— 操作面的回归由
 * merged/JsonToolTest / RegexToolTest / TimeToolTest / RandomToolTest
 *（#171 合并工具单测，操作面同源）承接。
 */
class BuiltinToolsV2Test {

    private val textDiff = TextDiffTool()

    private lateinit var root: File
    private lateinit var fileHash: FileHashTool

    @Before
    fun createSandbox() {
        root = Files.createTempDirectory("v2tools-hashroot").toFile()
        fileHash = FileHashTool(root)
        File(root, "hello.txt").writeText("hello world\n")
        File(root, "subdir").mkdirs()
    }

    @After
    fun destroySandbox() {
        root.deleteRecursively()
    }

    // ═══════════════════════════════════════════════════════════
    // Helpers
    // ═══════════════════════════════════════════════════════════

    private suspend fun run(tool: AgentTool, args: String): String = tool.execute(args)

    private suspend fun structured(tool: AgentTool, args: String): ToolResult =
        (tool as StructuredAgentTool).executeStructured(args)

    /** Build a JSON arguments object from typed pairs (lists become string arrays). */
    private fun jsonArgs(vararg pairs: Pair<String, Any?>): String = buildJsonObject {
        for ((key, value) in pairs) {
            when (value) {
                is String -> put(key, value)
                is Boolean -> put(key, value)
                is Int -> put(key, value)
                is Long -> put(key, value)
                is Double -> put(key, value)
                is List<*> -> putJsonArray(key) { value.forEach { add(JsonPrimitive(it.toString())) } }
                else -> throw IllegalArgumentException("unsupported arg: $key=$value")
            }
        }
    }.toString()

    private fun parseArray(text: String): JsonArray = Json.parseToJsonElement(text) as JsonArray

    /** Digests of the 12-byte vector "hello world\n", computed with md5sum / sha256sum. */
    private val HELLO_MD5 = "6f5902ac237024bdd0c176cb93063dc4"
    private val HELLO_SHA256 = "a948904f2f0f479b8f8197694b30184b0d2ed1c1cd2a1ec0fb85d299a192a447"

    // ═══════════════════════════════════════════════════════════
    // TextDiff
    // ═══════════════════════════════════════════════════════════

    @Test
    fun `TextDiff identical texts report identical`() = runTest {
        assertEquals("identical (no changes)", run(textDiff, jsonArgs("text1" to "a\nb\n", "text2" to "a\nb\n")))
        assertEquals(
            "identical (no changes)",
            run(textDiff, jsonArgs("text1" to "a\nb", "text2" to "a\nb", "format" to "stat"))
        )
    }

    @Test
    fun `TextDiff insertion appears as a plus line`() = runTest {
        val out = run(textDiff, jsonArgs("text1" to "first\nsecond\nthird", "text2" to "first\nsecond\nthird\nfourth"))
        assertTrue(out.startsWith("--- text1"))
        assertTrue(out.contains("+++ text2"))
        assertTrue(out.contains("@@"))
        assertTrue(out.contains("+fourth"))
        assertFalse(out.contains("-fourth"))
    }

    @Test
    fun `TextDiff deletion appears as a minus line`() = runTest {
        val out = run(textDiff, jsonArgs("text1" to "a\nb\nc", "text2" to "a\nc"))
        assertTrue(out.contains("-b"))
        assertFalse(out.contains("+b"))
        val stat = run(textDiff, jsonArgs("text1" to "a\nb\nc", "text2" to "a\nc", "format" to "stat"))
        assertEquals("0 line(s) added, 1 line(s) removed", stat)
    }

    @Test
    fun `TextDiff modification counts one added and one removed`() = runTest {
        val a = "one\ntwo\nthree"
        val b = "one\nTWO\nthree"
        val stat = run(textDiff, jsonArgs("text1" to a, "text2" to b, "format" to "stat"))
        assertEquals("1 line(s) added, 1 line(s) removed", stat)
        val unified = run(textDiff, jsonArgs("text1" to a, "text2" to b))
        assertTrue(unified.contains("-two"))
        assertTrue(unified.contains("+TWO"))
    }

    @Test
    fun `TextDiff insertion stat summary format`() = runTest {
        val stat = run(textDiff, jsonArgs("text1" to "first\nsecond\nthird", "text2" to "first\nsecond\nthird\nfourth", "format" to "stat"))
        assertEquals("1 line(s) added, 0 line(s) removed", stat)
    }

    @Test
    fun `TextDiff json format is a parseable op list`() = runTest {
        val out = run(textDiff, jsonArgs("text1" to "one\ntwo\nthree", "text2" to "one\nTWO\nthree", "format" to "json"))
        val ops = parseArray(out)
        assertTrue(ops.isNotEmpty())
        val kinds = ops.map { it.jsonObject["op"]!!.jsonPrimitive.content }
        assertTrue(kinds.contains("insert"))
        assertTrue(kinds.contains("delete"))
        val inserted = ops.filter { it.jsonObject["op"]!!.jsonPrimitive.content == "insert" }
            .sumOf { it.jsonObject["lines"]!!.jsonArray.size }
        val deleted = ops.filter { it.jsonObject["op"]!!.jsonPrimitive.content == "delete" }
            .sumOf { it.jsonObject["lines"]!!.jsonArray.size }
        assertEquals(1, inserted)
        assertEquals(1, deleted)
    }

    @Test
    fun `TextDiff contextLines zero renders only changed lines`() = runTest {
        val out = run(textDiff, jsonArgs("text1" to "1\n2\n3\n4\n5", "text2" to "1\n2\nX\n4\n5", "contextLines" to 0))
        val lines = out.lines()
        val hunkStart = lines.indexOfFirst { it.startsWith("@@") }
        assertTrue(hunkStart >= 0)
        assertEquals(listOf("-3", "+X"), lines.drop(hunkStart + 1))
    }

    @Test
    fun `TextDiff ignores crlf versus lf differences`() = runTest {
        val out = run(textDiff, jsonArgs("text1" to "a\r\nb", "text2" to "a\nb"))
        assertEquals("identical (no changes)", out)
    }

    @Test
    fun `TextDiff ignores a trailing newline`() = runTest {
        val out = run(textDiff, jsonArgs("text1" to "a\n", "text2" to "a"))
        assertEquals("identical (no changes)", out)
    }

    // ═══════════════════════════════════════════════════════════
    // FileHash
    // ═══════════════════════════════════════════════════════════

    @Test
    fun `FileHash md5 matches the known vector`() = runTest {
        val out = run(fileHash, jsonArgs("path" to "hello.txt", "algorithm" to "md5"))
        assertEquals("$HELLO_MD5  hello.txt  (12 bytes, md5)", out)
    }

    @Test
    fun `FileHash sha256 default matches the known vector`() = runTest {
        val out = run(fileHash, jsonArgs("path" to "hello.txt"))
        assertEquals("$HELLO_SHA256  hello.txt  (12 bytes, sha256)", out)
        assertTrue(Regex("^[0-9a-f]{64}$").matches(out.substringBefore("  ")))
    }

    @Test
    fun `FileHash rejects path traversal as a sandbox violation`() = runTest {
        val args = jsonArgs("path" to "../outside.txt")
        val out = run(fileHash, args)
        assertTrue(out.startsWith("Error:"))
        assertTrue(out.contains("sandbox"))
        assertEquals(ToolErrorCode.SANDBOX_VIOLATION, structured(fileHash, args).error?.code)
    }

    @Test
    fun `FileHash absolute path never escapes the sandbox root`() = runTest {
        // The leading '/' is stripped and the path resolves inside the temp root,
        // where no such file exists — an Error either way, never the real /etc/passwd.
        val out = run(fileHash, jsonArgs("path" to "/etc/passwd"))
        assertTrue(out.startsWith("Error:"))
        assertFalse(out.contains("bytes, "))
    }

    @Test
    fun `FileHash missing file is not found`() = runTest {
        val args = jsonArgs("path" to "ghost.txt")
        val out = run(fileHash, args)
        assertTrue(out.startsWith("Error:"))
        assertTrue(out.contains("no such file"))
        assertEquals(ToolErrorCode.NOT_FOUND, structured(fileHash, args).error?.code)
    }

    @Test
    fun `FileHash algorithm all reports four digests with distinct lengths`() = runTest {
        val out = run(fileHash, jsonArgs("path" to "hello.txt", "algorithm" to "all"))
        val lines = out.lines()
        assertEquals(4, lines.size)
        assertEquals(setOf(32, 40, 64, 128), lines.map { it.substringBefore("  ").length }.toSet())
        assertTrue(lines[0].endsWith("(12 bytes, md5)"))
        assertTrue(lines[3].endsWith("(12 bytes, sha512)"))
    }

    @Test
    fun `FileHash directory is an invalid path error`() = runTest {
        val args = jsonArgs("path" to "subdir")
        val out = run(fileHash, args)
        assertTrue(out.startsWith("Error:"))
        assertTrue(out.contains("path"))
        val result = structured(fileHash, args)
        assertEquals(ToolErrorCode.INVALID_ARGUMENT, result.error?.code)
        assertEquals("path", result.error?.field)
    }

    @Test
    fun `FileHash rejects a symlink escaping the sandbox root`() = runTest {
        val outside = Files.createTempFile("v2tools-outside", ".txt").toFile().apply { writeText("secret") }
        val link = File(root, "escape.txt")
        try {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
        } catch (e: java.io.IOException) {
            outside.delete()
            Assume.assumeNoException("symlinks unavailable on this filesystem", e)
        }
        val out = run(fileHash, jsonArgs("path" to "escape.txt"))
        outside.delete()
        assertTrue(out.startsWith("Error:"))
        assertTrue(out.contains("sandbox"))
    }
}
