package com.apex.agent.core.tools.builtin

import com.apex.agent.core.tools.AgentTool
import com.apex.agent.core.tools.StructuredAgentTool
import com.apex.agent.core.tools.ToolErrorCode
import com.apex.agent.core.tools.ToolResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JUnit4 tests for the second wave of Tool System v2 builtins:
 * [CsvQueryTool] (CsvQuery), [BaseConvertTool] (BaseConvert),
 * [StringDistanceTool] (StringDistance), [UnitConvertTool] (UnitConvert)
 * and [XmlExtractTool] (XmlExtract).
 *
 * Conventions (mirroring DefaultToolExecutorStreamingTest):
 * - JUnit4 (`org.junit.Test` / `org.junit.Assert`);
 * - `runTest { }` because `AgentTool.execute` is suspend;
 * - success cases assert on the rendered string protocol, failures assert
 *   `Error:`-prefixed output plus structured error code / field through
 *   [StructuredAgentTool.executeStructured].
 *
 * Determinism: every assertion is pure (no wall clock, no RNG).
 *
 * #589：RandomGenerateLegacy / CronNextLegacy / DurationConvertLegacy 的用例
 * 已随旧工具类删除 —— 操作面的回归由 merged/RandomToolTest / TimeToolTest
 *（#171 合并工具单测，cron/duration 固定时刻与固定 seed 语义同源）承接。
 */
class DataTimeToolsV2Test {

    private val csvQuery = CsvQueryTool()
    private val baseConvert = BaseConvertTool()
    private val distance = StringDistanceTool()
    private val unitConvert = UnitConvertTool()
    private val xml = XmlExtractTool()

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

    private val CSV_BASIC = "name,price\nAda,12\nAlan,8\nBob,15"
    private val CSV_SCORE = "name,score\nA,3\nB,1\nC,2"

    private val RSS = """
        <rss version="2.0">
          <channel>
            <title>My Feed</title>
            <item id="1" type="news"><title>First story</title></item>
            <item id="2" type="blog"><title>Second story</title></item>
            <item id="3" type="news"><title>Third story</title></item>
          </channel>
        </rss>
    """.trimIndent()

    // ═══════════════════════════════════════════════════════════
    // CsvQuery
    // ═══════════════════════════════════════════════════════════

    @Test
    fun `CsvQuery numeric where filter keeps the matching rows`() = runTest {
        val out = run(csvQuery, jsonArgs("csv" to CSV_BASIC, "where" to "price > 10"))
        val obj = Json.parseToJsonElement(out).jsonObject
        assertEquals(2, obj["rows"]!!.jsonPrimitive.int)
        val data = obj["data"]!!.jsonArray
        assertEquals("Ada", data[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("15", data[1].jsonObject["price"]!!.jsonPrimitive.content)
    }

    @Test
    fun `CsvQuery auto detects the semicolon delimiter`() = runTest {
        val out = run(csvQuery, jsonArgs("csv" to "a;b\n1;2\n3;4"))
        val obj = Json.parseToJsonElement(out).jsonObject
        assertEquals(2, obj["rows"]!!.jsonPrimitive.int)
        assertEquals("1", obj["data"]!!.jsonArray[0].jsonObject["a"]!!.jsonPrimitive.content)
    }

    @Test
    fun `CsvQuery quoted fields keep commas and newlines`() = runTest {
        val csvText = "name,notes\n\"Smith, John\",\"line1\nline2\""
        val out = run(csvQuery, jsonArgs("csv" to csvText))
        val row = Json.parseToJsonElement(out).jsonObject["data"]!!.jsonArray[0].jsonObject
        assertEquals("Smith, John", row["name"]!!.jsonPrimitive.content)
        assertEquals("line1\nline2", row["notes"]!!.jsonPrimitive.content)
    }

    @Test
    fun `CsvQuery header false synthesizes column names`() = runTest {
        val out = run(csvQuery, jsonArgs("csv" to "10,20\n30,40", "header" to false))
        val obj = Json.parseToJsonElement(out).jsonObject
        val columns = obj["columns"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("column_1", "column_2"), columns)
        val data = obj["data"]!!.jsonArray
        assertEquals(2, data.size)
        assertEquals("10", data[0].jsonObject["column_1"]!!.jsonPrimitive.content)
    }

    @Test
    fun `CsvQuery unknown select column lists the valid columns`() = runTest {
        val out = run(csvQuery, jsonArgs("csv" to CSV_BASIC, "select" to listOf("nam")))
        assertTrue(out.startsWith("Error:"))
        assertTrue(out.contains("valid columns"))
        assertTrue(out.contains("name"))
    }

    @Test
    fun `CsvQuery where contains matches substrings`() = runTest {
        val out = run(csvQuery, jsonArgs("csv" to "name,city\nAda,Berlin\nAlan,Boston", "where" to "city contains Bo"))
        val obj = Json.parseToJsonElement(out).jsonObject
        assertEquals(1, obj["rows"]!!.jsonPrimitive.int)
        assertEquals("Alan", obj["data"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `CsvQuery numeric sort descending reorders rows`() = runTest {
        val out = run(csvQuery, jsonArgs("csv" to CSV_SCORE, "sort_by" to "score", "sort_desc" to true))
        val data = Json.parseToJsonElement(out).jsonObject["data"]!!.jsonArray
        assertEquals("A", data[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("C", data[1].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("B", data[2].jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `CsvQuery limit caps the output rows`() = runTest {
        val out = run(csvQuery, jsonArgs("csv" to "n\n1\n2\n3\n4\n5", "limit" to 2))
        val obj = Json.parseToJsonElement(out).jsonObject
        assertEquals(2, obj["rows"]!!.jsonPrimitive.int)
        assertEquals("1", obj["data"]!!.jsonArray[0].jsonObject["n"]!!.jsonPrimitive.content)
    }

    @Test
    fun `CsvQuery zero matched rows is still a success`() = runTest {
        val out = run(csvQuery, jsonArgs("csv" to CSV_BASIC, "where" to "price > 100"))
        assertFalse(out.startsWith("Error:"))
        assertTrue(out.contains("0 rows matched"))
        assertTrue(out.contains("\"data\": []"))
    }

    @Test
    fun `CsvQuery csv format re-quotes fields on output`() = runTest {
        val out = run(csvQuery, jsonArgs("csv" to "name,notes\n\"Smith, John\",plain", "format" to "csv"))
        assertEquals(listOf("name,notes", "\"Smith, John\",plain"), out.trimEnd().lines())
    }

    // ═══════════════════════════════════════════════════════════
    // BaseConvert
    // ═══════════════════════════════════════════════════════════

    @Test
    fun `BaseConvert decimal to hex`() = runTest {
        val out = run(baseConvert, jsonArgs("value" to "255", "to_base" to 16))
        assertEquals("ff", out.lowercase())
    }

    @Test
    fun `BaseConvert hex to decimal`() = runTest {
        val out = run(baseConvert, jsonArgs("value" to "ff", "from_base" to 16, "to_base" to 10))
        assertEquals("255", out)
    }

    @Test
    fun `BaseConvert 0x prefix auto adjusts the source base`() = runTest {
        val out = run(baseConvert, jsonArgs("value" to "0xff", "from_base" to 10, "to_base" to 10))
        assertEquals("255", out.lines()[0])
        assertTrue(out.contains("(input was 255 in base 16)"))
    }

    @Test
    fun `BaseConvert binary to decimal`() = runTest {
        val out = run(baseConvert, jsonArgs("value" to "1010", "from_base" to 2, "to_base" to 10))
        assertEquals("10", out)
    }

    @Test
    fun `BaseConvert base 36 roundtrip`() = runTest {
        val out = run(baseConvert, jsonArgs("value" to "zz", "from_base" to 36, "to_base" to 10))
        assertEquals("1295", out)
        val back = run(baseConvert, jsonArgs("value" to out, "from_base" to 10, "to_base" to 36))
        assertEquals("ZZ", back)
    }

    @Test
    fun `BaseConvert big hex value roundtrips`() = runTest {
        val hex = "f".repeat(64)
        val decimal = run(baseConvert, jsonArgs("value" to hex, "from_base" to 16, "to_base" to 10))
        val back = run(baseConvert, jsonArgs("value" to decimal, "from_base" to 10, "to_base" to 16))
        assertTrue(back.equals(hex, ignoreCase = true))
        assertEquals(64, back.length)
    }

    @Test
    fun `BaseConvert invalid digit names the digit and the base`() = runTest {
        val args = jsonArgs("value" to "8", "from_base" to 8, "to_base" to 10)
        val out = run(baseConvert, args)
        assertTrue(out.startsWith("Error:"))
        assertTrue(out.contains("'8'"))
        assertTrue(out.contains("base 8"))
        val result = structured(baseConvert, args)
        assertEquals(ToolErrorCode.INVALID_ARGUMENT, result.error?.code)
        assertEquals("value", result.error?.field)
    }

    @Test
    fun `BaseConvert bases outside 2 to 36 are rejected`() = runTest {
        assertTrue(run(baseConvert, jsonArgs("value" to "1", "from_base" to 1, "to_base" to 10)).startsWith("Error:"))
        val badTo = jsonArgs("value" to "1", "to_base" to 37)
        assertTrue(run(baseConvert, badTo).startsWith("Error:"))
        assertEquals("to_base", structured(baseConvert, badTo).error?.field)
    }

    @Test
    fun `BaseConvert group groups digits in fours`() = runTest {
        val out = run(baseConvert, jsonArgs("value" to "255", "to_base" to 2, "group" to true))
        assertEquals("1111 1111", out)
    }

    // ═══════════════════════════════════════════════════════════
    // StringDistance
    // ═══════════════════════════════════════════════════════════

    @Test
    fun `StringDistance levenshtein kitten sitting is three`() = runTest {
        val out = run(distance, jsonArgs("text1" to "kitten", "text2" to "sitting"))
        assertEquals("distance: 3", out.lines()[0])
        assertTrue(out.contains("algorithm: levenshtein"))
    }

    @Test
    fun `StringDistance damerau kitten sitting is still three`() = runTest {
        val out = run(distance, jsonArgs("text1" to "kitten", "text2" to "sitting", "algorithm" to "damerau"))
        assertTrue(out.contains("distance: 3"))
        assertTrue(out.contains("algorithm: damerau"))
    }

    @Test
    fun `StringDistance damerau transposition beats levenshtein`() = runTest {
        val damerau = run(distance, jsonArgs("text1" to "abc", "text2" to "acb", "algorithm" to "damerau"))
        assertTrue(damerau.contains("distance: 1"))
        val levenshtein = run(distance, jsonArgs("text1" to "abc", "text2" to "acb", "algorithm" to "levenshtein"))
        assertTrue(levenshtein.contains("distance: 2"))
    }

    @Test
    fun `StringDistance jaro winkler martha marhta is 0_961111`() = runTest {
        val out = run(distance, jsonArgs("text1" to "MARTHA", "text2" to "MARHTA", "algorithm" to "jaro_winkler"))
        assertTrue(out.contains("similarity: 0.961111"))
        assertTrue(out.contains("algorithm: jaro_winkler"))
    }

    @Test
    fun `StringDistance similarity is one minus distance over length`() = runTest {
        val out = run(distance, jsonArgs("text1" to "kitten", "text2" to "sitting"))
        assertTrue(out.contains("similarity: 0.571429"))
    }

    @Test
    fun `StringDistance empty strings have distance zero and similarity one`() = runTest {
        val out = run(distance, jsonArgs("text1" to "", "text2" to ""))
        assertTrue(out.contains("distance: 0"))
        assertTrue(out.contains("similarity: 1.0"))
    }

    // ═══════════════════════════════════════════════════════════
    // UnitConvert
    // ═══════════════════════════════════════════════════════════

    @Test
    fun `UnitConvert five km to meters`() = runTest {
        val out = run(unitConvert, jsonArgs("value" to 5, "from" to "km", "to" to "m"))
        assertEquals("5 km = 5000 m\nfactor: 1000", out)
    }

    @Test
    fun `UnitConvert one mile to meters`() = runTest {
        val out = run(unitConvert, jsonArgs("value" to 1, "from" to "mi", "to" to "m"))
        assertTrue(out.contains("1609.34"))
    }

    @Test
    fun `UnitConvert boiling celsius to fahrenheit without factor line`() = runTest {
        val out = run(unitConvert, jsonArgs("value" to 100, "from" to "C", "to" to "F"))
        assertEquals("100 C = 212 F", out)
        assertFalse(out.contains("factor"))
    }

    @Test
    fun `UnitConvert minus forty celsius equals minus forty fahrenheit`() = runTest {
        val out = run(unitConvert, jsonArgs("value" to -40, "from" to "C", "to" to "F"))
        assertEquals("-40 C = -40 F", out)
    }

    @Test
    fun `UnitConvert zero celsius to kelvin`() = runTest {
        val out = run(unitConvert, jsonArgs("value" to 0, "from" to "C", "to" to "K"))
        assertEquals("0 C = 273.15 K", out)
    }

    @Test
    fun `UnitConvert kibibyte versus kilobyte`() = runTest {
        val kib = run(unitConvert, jsonArgs("value" to 1, "from" to "KiB", "to" to "B"))
        assertEquals("1 KiB = 1024 B\nfactor: 1024", kib)
        val kb = run(unitConvert, jsonArgs("value" to 1, "from" to "KB", "to" to "B"))
        assertEquals("1 KB = 1000 B\nfactor: 1000", kb)
    }

    @Test
    fun `UnitConvert ten kmh to mph`() = runTest {
        val out = run(unitConvert, jsonArgs("value" to 10, "from" to "kmh", "to" to "mph"))
        assertTrue(out.contains("6.21"))
    }

    @Test
    fun `UnitConvert thousand grams to kilograms`() = runTest {
        val out = run(unitConvert, jsonArgs("value" to 1000, "from" to "g", "to" to "kg"))
        assertTrue(out.startsWith("1000 g = 1 kg"))
    }

    @Test
    fun `UnitConvert unknown unit suggests the known units`() = runTest {
        val args = jsonArgs("value" to 1, "from" to "lightyear", "to" to "m")
        val out = run(unitConvert, args)
        assertTrue(out.startsWith("Error:"))
        assertTrue(out.contains("known units"))
        val result = structured(unitConvert, args)
        assertEquals(ToolErrorCode.INVALID_ARGUMENT, result.error?.code)
        assertEquals("from", result.error?.field)
    }

    @Test
    fun `UnitConvert incompatible units are rejected`() = runTest {
        val out = run(unitConvert, jsonArgs("value" to 1, "from" to "m", "to" to "kg"))
        assertTrue(out.startsWith("Error:"))
        assertTrue(out.contains("incompatible"))
    }

    // ═══════════════════════════════════════════════════════════
    // XmlExtract
    // ═══════════════════════════════════════════════════════════

    @Test
    fun `XmlExtract channel title is a single value`() = runTest {
        val out = run(xml, jsonArgs("xml" to RSS, "path" to "rss/channel/title"))
        assertEquals("My Feed", out)
    }

    @Test
    fun `XmlExtract item index is one based`() = runTest {
        val out = run(xml, jsonArgs("xml" to RSS, "path" to "rss/channel/item[1]/title"))
        assertEquals("First story", out)
    }

    @Test
    fun `XmlExtract wildcard returns all item titles`() = runTest {
        val out = run(xml, jsonArgs("xml" to RSS, "path" to "rss/channel/item[*]/title"))
        assertEquals("First story\nSecond story\nThird story", out)
    }

    @Test
    fun `XmlExtract attribute filter selects matching items`() = runTest {
        val out = run(xml, jsonArgs("xml" to RSS, "path" to "rss/channel/item[@type='news']/title"))
        assertEquals("First story\nThird story", out)
    }

    @Test
    fun `XmlExtract attr mode returns attribute values`() = runTest {
        val out = run(xml, jsonArgs("xml" to RSS, "path" to "rss/channel/item[2]", "attr" to "id"))
        assertEquals("2", out)
    }

    @Test
    fun `XmlExtract matches namespace-prefixed elements by local name`() = runTest {
        val doc = """<rss:feed xmlns:rss="http://example.com/ns"><rss:channel><rss:title>Namespaced title</rss:title></rss:channel></rss:feed>"""
        val out = run(xml, jsonArgs("xml" to doc, "path" to "feed/channel/title"))
        assertEquals("Namespaced title", out)
    }

    @Test
    fun `XmlExtract no match is structured not found`() = runTest {
        val args = jsonArgs("xml" to RSS, "path" to "rss/channel/missing")
        val out = run(xml, args)
        assertTrue(out.startsWith("Error:"))
        assertTrue(out.contains("no elements matched"))
        assertEquals(ToolErrorCode.NOT_FOUND, structured(xml, args).error?.code)
    }

    @Test
    fun `XmlExtract malformed xml is an invalid argument`() = runTest {
        val args = jsonArgs("xml" to "<rss><channel>", "path" to "rss/channel")
        val out = run(xml, args)
        assertTrue(out.startsWith("Error:"))
        val result = structured(xml, args)
        assertEquals(ToolErrorCode.INVALID_ARGUMENT, result.error?.code)
        assertEquals("xml", result.error?.field)
    }

    @Test
    fun `XmlExtract rejects doctype declarations`() = runTest {
        val doc = """<!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><rss><channel><title>&xxe;</title></channel></rss>"""
        val args = jsonArgs("xml" to doc, "path" to "rss/channel/title")
        val out = run(xml, args)
        assertTrue(out.startsWith("Error:"))
        assertEquals(ToolErrorCode.INVALID_ARGUMENT, structured(xml, args).error?.code)
    }
}
