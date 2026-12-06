package com.arox.agent.core.tools.catalog

import com.arox.agent.core.llm.ToolDefinition
import com.arox.agent.core.tools.AgentTool
import com.arox.agent.core.tools.ToolRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * # Tool System v4 — catalog core unit tests
 *
 * Covers the four pillars that fix "直接发送对话就报错":
 * 1. [ToolNameSanitizer] — dotted ids become provider-legal names, collision-free;
 * 2. [ToolSchemaSanitizer] — schemas always parse, unsafe keywords dropped;
 * 3. [ToolRequestBudget] — CORE-only default plan, forced plan, budget clamps;
 * 4. [ToolActivationStore] + catalog meta-tools — progressive disclosure loop.
 */
class ToolSystemV4CatalogTest {

    // ── fakes ─────────────────────────────────────────────────────

    private class FakeTool(
        override val id: String,
        override val description: String = "Test tool $id",
        override val parametersSchema: String = """{"type":"object","properties":{}}"""
    ) : AgentTool {
        override val name: String = "Fake $id"
        override suspend fun execute(arguments: String): String = "ok"
    }

    private class FakeRegistry(tools: List<AgentTool>) : ToolRegistry {
        private val map = linkedMapOf<String, AgentTool>()
        init { tools.forEach { map[it.id] = it } }
        override fun register(tool: AgentTool) { map[tool.id] = tool }
        override fun unregister(toolId: String) { map.remove(toolId) }
        override fun getTool(toolId: String): AgentTool? = map[toolId]
        override fun getAllTools(): List<AgentTool> = map.values.toList()
        override fun getToolDefinitions(): List<ToolDefinition> =
            map.values.map { ToolDefinition(it.id, it.description, it.parametersSchema) }
    }

    private fun registryOf(vararg ids: String): FakeRegistry =
        FakeRegistry(ids.map { FakeTool(it) })

    // ── ToolNameSanitizer ─────────────────────────────────────────

    @Test
    fun `pascal case ids stay untouched and legacy spellings fold to pascal case`() {
        // v5：注册表 id 本身就是无分隔符 PascalCase → 清洗是恒等映射
        assertEquals("TerminalExec", ToolNameSanitizer.sanitize("TerminalExec"))
        assertEquals("TerminalLinuxBootstrap", ToolNameSanitizer.sanitize("TerminalLinuxBootstrap"))
        // 旧书写（点号/下划线/连字符）折叠成 PascalCase，不再产出下划线
        assertEquals("TerminalExec", ToolNameSanitizer.sanitize("terminal.exec"))
        assertEquals("ReadFile", ToolNameSanitizer.sanitize("read_file"))
        assertEquals("WebSearch", ToolNameSanitizer.sanitize("web-search"))
    }

    @Test
    fun `illegal characters fold to pascal case and empty becomes Tool`() {
        assertEquals("ABC", ToolNameSanitizer.sanitize("a b-c!"))
        assertEquals("Tool", ToolNameSanitizer.sanitize("..."))
    }

    @Test
    fun `long names clamp to 64 chars`() {
        val name = ToolNameSanitizer.sanitize("a".repeat(100))
        assertTrue(name.length <= 64)
    }

    @Test
    fun `colliding sanitized names are disambiguated deterministically`() {
        // a.b 与 a_b 都折叠成 AB → 后缀消解，映射不互踩
        val mapping = ToolNameSanitizer.buildMapping(listOf("a.b", "a_b"))
        assertEquals("AB", mapping["a.b"])
        assertEquals("AB2", mapping["a_b"])
    }

    @Test
    fun `resolveRegistryId round trips and falls back to legacy aliases`() {
        val ids = listOf("TerminalExec", "Read")
        val mapping = ToolNameSanitizer.buildMapping(ids)
        assertEquals("TerminalExec", ToolNameSanitizer.resolveRegistryId("TerminalExec", mapping))
        assertEquals("Read", ToolNameSanitizer.resolveRegistryId("Read", mapping))
        // v5：模型回显改名前的旧 id 时经 ToolIdAliases 归一（read_file → Read）
        assertEquals("Read", ToolNameSanitizer.resolveRegistryId("read_file", mapping))
        // unknown name falls back to itself (registry id direct lookup path)
        assertEquals("whatever", ToolNameSanitizer.resolveRegistryId("whatever", mapping))
    }

    // ── ToolIdAliases 幻觉名兜底（2026-10「执行命令出错率特别高」修复）──

    @Test
    fun `hallucinated shell tool names resolve to TerminalExec`() {
        // 训练自 Claude Code / OpenAI 工具集的模型常调用不存在的 bash/sh ——
        // 别名表静默路由到 TerminalExec，不再产生 Unknown tool 错误回合。
        assertEquals("TerminalExec", ToolIdAliases.canonical("bash"))
        assertEquals("TerminalExec", ToolIdAliases.canonical("Bash"))
        assertEquals("TerminalExec", ToolIdAliases.canonical("sh"))
        assertEquals("TerminalExec", ToolIdAliases.canonical("run_command"))
        assertEquals("TerminalExec", ToolIdAliases.canonical("execute_command"))
        assertTrue(ToolIdAliases.isHallucinatedAlias("bash"))
        assertFalse(ToolIdAliases.isHallucinatedAlias("TerminalExec"))
    }

    @Test
    fun `hallucinated aliases never shadow legacy ids`() {
        // shell_execute 是 LEGACY_TO_CURRENT 里真实存在过的旧 id（→ ShellExecute）
        // —— 幻觉表不得劫持它（两表键集无交集是硬约束）。
        assertEquals("ShellExecute", ToolIdAliases.canonical("shell_execute"))
        val overlap = ToolIdAliases.LEGACY_TO_CURRENT.keys intersect ToolIdAliases.HALLUCINATION_ALIASES.keys
        assertTrue("幻觉表与旧表键冲突: $overlap", overlap.isEmpty())
    }

    @Test
    fun `registry lookup resolves hallucinated bash to real tool`() {
        // 端到端：getTool("bash") 在注册了 TerminalExec 的注册表里命中真工具
        //（getTool 链：精确 → canonical → ignoreCase → sanitize）。
        val registry = com.arox.agent.core.tools.DefaultToolRegistry()
        registry.register(FakeTool("TerminalExec"))
        registry.register(FakeTool("Read"))
        assertEquals("TerminalExec", registry.getTool("bash")?.id)
        assertEquals("Read", registry.getTool("file_read")?.id)
        // 精确 id 优先于别名：注册表里有 bash 工具时直接命中，不被别名劫持
        registry.register(FakeTool("bash"))
        assertEquals("bash", registry.getTool("bash")?.id)
    }

    // ── ToolSchemaSanitizer ───────────────────────────────────────

    @Test
    fun `invalid json becomes object skeleton`() {
        val out = ToolSchemaSanitizer.sanitize("{{{not json")
        assertTrue(out.contains("\"type\":\"object\""))
    }

    @Test
    fun `required entries filtered to existing properties`() {
        val out = ToolSchemaSanitizer.sanitize(
            """{"type":"object","properties":{"a":{"type":"string"}},"required":["a","ghost"]}"""
        )
        assertTrue(out.contains(""""required":["a"]"""))
        assertFalse(out.contains("ghost"))
    }

    @Test
    fun `unsafe keywords dropped but safe ones kept`() {
        val dollarSchema = "\$" + "schema"
        val input = """{"type":"object","$dollarSchema":"http://x","title":"t","examples":[1],
               "properties":{"p":{"type":"string","patternProperties":{},"x-ext":1}},
               "patternProperties":{},"additionalProperties":{"type":"string"}}"""
        val out = ToolSchemaSanitizer.sanitize(input)
        assertFalse(out.contains("\$schema"))
        assertFalse(out.contains("title"))
        assertFalse(out.contains("examples"))
        assertFalse(out.contains("patternProperties"))
        assertTrue(out.contains(""""type":"object""""))
    }

    @Test
    fun `oversized schema clamps descriptions and keeps shape`() {
        // 2026-11 形状保真：体积大头（单条超长 description）先被夹紧，
        // 参数形状保留而非整塌为空骨架 —— 旧断言（整塌 ≤100 字符）随行为退役。
        val giant = """{"type":"object","properties":{"p":{"type":"string","description":"${"x".repeat(20_000)}"}}}"""
        val out = ToolSchemaSanitizer.sanitize(giant)
        assertTrue(out.length <= ToolSchemaSanitizer.MAX_SCHEMA_CHARS)
        assertTrue("参数形状保留", out.contains(""""type":"string""""))
        assertTrue("属性键保留", out.contains(""""p""""))
    }

    @Test
    fun `oversized schema beyond clamping still collapses to skeleton`() {
        // 体积大头不是 description（海量属性节点）→ 夹紧后仍超预算 → 空骨架兜底
        val manyProps = (1..3000).joinToString(",") { """"k$it":{"type":"string"}""" }
        val giant = """{"type":"object","properties":{$manyProps}}"""
        val out = ToolSchemaSanitizer.sanitize(giant)
        assertTrue(out.length <= 100)
    }

    @Test
    fun `ref and defs are inlined with cycle cut`() {
        // 2026-11：$ref/$defs 内联（Gemini/严格网关拒绝 $ref；旧实现整个丢弃
        // → 节点变 {}，模型瞎猜参数）。同 def 双引用各自展开；自引用环切断。
        val schema = """
            {"type":"object","properties":{
              "a":{"${'$'}ref":"#/${'$'}defs/T"},
              "b":{"${'$'}ref":"#/${'$'}defs/T"},
              "self":{"${'$'}ref":"#/properties/self"}},
            "${'$'}defs":{"T":{"type":"object","properties":{"v":{"type":"string"}}}}}
        """.trimIndent()
        val out = ToolSchemaSanitizer.sanitize(schema)
        assertFalse(out.contains("${'$'}ref"))
        assertFalse(out.contains("${'$'}defs"))
        assertTrue("被引用形状就位", out.contains(""""type":"string""""))
        // 陷阱：四引号 raw string 的首尾引号会进入内容 —— """"v":""" 的实际模式是 "v":"
        //（多吞一个尾引号），对 `"v":{` 永远计 0。改用显式转义（AGENTS.md Kotlin 陷阱 #6）。
        assertEquals("双引用各自展开", 2, Regex("\"v\":").findAll(out).count())
    }

    @Test
    fun `type array normalizes to anyOf and folds single variant`() {
        // `["string","null"]` → anyOf 分支；未知类型值过滤
        val out = ToolSchemaSanitizer.sanitize(
            """{"type":"object","properties":{"p":{"type":["string","null"]},"q":{"type":["weird","integer"]}}}"""
        )
        assertTrue(out.contains(""""p"""))
        assertTrue(out.contains(""""anyOf""""))
        // 单一已知成员（weird 被滤掉，只剩 integer）折叠回标量
        assertTrue(out.contains(""""type":"integer""""))
    }

    @Test
    fun `oneOf becomes anyOf and allOf merges properties`() {
        val out = ToolSchemaSanitizer.sanitize(
            """{"type":"object","allOf":[{"properties":{"x":{"type":"string"},"y":{"type":"number"}},"required":["x"]},
               {"properties":{"z":{"type":"boolean"}}}],"oneOf":[{"type":"object"},{"type":"array"}]}"""
        )
        assertTrue("allOf 摊平后属性就位", out.contains(""""x""""))
        assertTrue("allOf 摊平后属性就位", out.contains(""""z""""))
        assertFalse("allOf 关键字消失", out.contains(""""allOf""""))
        assertTrue("oneOf 归一为 anyOf", out.contains(""""anyOf""""))
        assertFalse(out.contains(""""oneOf""""))
        assertTrue(out.contains(""""required":["x"]"""))
    }

    @Test
    fun `const becomes enum of one`() {
        val out = ToolSchemaSanitizer.sanitize(
            """{"type":"object","properties":{"p":{"const":"fixed"}}}"""
        )
        assertTrue(out.contains(""""enum":["fixed"]"""))
        assertFalse(out.contains(""""const""""))
    }

    @Test
    fun `clamp description truncates with marker`() {
        val out = ToolSchemaSanitizer.clampDescription("x".repeat(2000), 1024)
        assertTrue(out.length < 1100)
        assertTrue(out.contains("[description truncated"))
    }

    // ── ToolActivationStore ───────────────────────────────────────

    @Test
    fun `activate is idempotent and reset clears`() {
        val store = ToolActivationStore()
        assertTrue(store.activate("a"))
        assertFalse(store.activate("a"))
        assertEquals(setOf("a"), store.snapshot())
        store.reset()
        assertTrue(store.snapshot().isEmpty())
    }

    @Test
    fun `fifo eviction caps active set`() {
        val store = ToolActivationStore(maxActive = 3)
        listOf("a", "b", "c", "d").forEach { store.activate(it) }
        assertEquals(setOf("b", "c", "d"), store.snapshot())
    }

    // ── ToolRequestBudget ─────────────────────────────────────────

    @Test
    fun `default plan exposes core only and catalog meta tools`() {
        val registry = registryOf(
            "Read", "WebSearch", "AskUser", "ToolSearch", "ToolOpen", "ToolList",
            "GithubCreateIssue", "TerminalExec", "BrowserClick", "BrowserGetCookies", "TerminalExecLegacy"
        )
        val plan = ToolRequestBudget.planDefault(registry, ToolActivationStore())
        val names = plan.tools.map { it.name }.toSet()
        assertTrue("Read" in names)
        assertTrue("WebSearch" in names)
        assertTrue("ToolSearch" in names)
        // 浏览器高频入口随 CORE 预载（v1.5.0：一级大功能的主干路径直达）
        assertTrue("BrowserClick" in names)
        // non-core capabilities stay OUT of the request payload
        assertFalse("GithubCreateIssue" in names)
        // 长尾浏览器工具（Cookie 凭据读取）仍走 ToolSearch 渐进披露
        assertFalse("BrowserGetCookies" in names)
        // v5：现役 id 与旧别名不再撞名（TerminalExec vs TerminalExecLegacy）——
        // CORE 里发的是现役 id，legacy 别名永不下发。
        assertTrue("TerminalExec" in names)
        assertFalse("TerminalExecLegacy" in names)
        assertEquals("TerminalExec", plan.providerNameToId["TerminalExec"])
    }

    @Test
    fun `activated tools join the default plan`() {
        val registry = registryOf("Read", "GithubCreateIssue", "ToolSearch")
        val activation = ToolActivationStore()
        activation.activate("GithubCreateIssue")
        val plan = ToolRequestBudget.planDefault(registry, activation)
        val names = plan.tools.map { it.name }
        assertTrue("GithubCreateIssue" in names)
    }

    @Test
    fun `exposeAll widens to the whole non-legacy registry`() {
        val registry = registryOf("Read", "GithubCreateIssue", "BrowserClick", "TerminalExecLegacy")
        val plan = ToolRequestBudget.planDefault(registry, ToolActivationStore(), exposeAll = true)
        val names = plan.tools.map { it.name }.toSet()
        assertTrue("GithubCreateIssue" in names)
        assertTrue("BrowserClick" in names)
        // legacy alias still excluded even in expose-all mode
        assertFalse("TerminalExecLegacy" in names)
        assertEquals(3, plan.tools.size)
    }

    @Test
    fun `forced plan carries only forced ids and reports unknown ones`() {
        val registry = registryOf("Read", "WebSearch", "GithubCreateIssue", "ToolSearch")
        val plan = ToolRequestBudget.planForced(registry, setOf("WebSearch", "no_such_tool"))
        assertEquals(listOf("WebSearch"), plan.tools.map { it.name })
        assertTrue(plan.droppedByBudget.any { it.contains("no_such_tool") })
    }

    @Test
    fun `coreOnly degradation drops activations and exposeAll`() {
        val registry = registryOf("Read", "GithubCreateIssue", "ToolSearch")
        val activation = ToolActivationStore().apply { activate("GithubCreateIssue") }
        val plan = ToolRequestBudget.planDefault(registry, activation, exposeAll = true, coreOnly = true)
        val names = plan.tools.map { it.name }.toSet()
        assertFalse("GithubCreateIssue" in names)
        assertTrue("Read" in names)
    }

    @Test
    fun `plan output is name-sorted for provider prompt-cache stability`() {
        val registry = registryOf("Read", "AskUser", "WebSearch", "ToolSearch")
        val plan = ToolRequestBudget.planDefault(registry, ToolActivationStore())
        val names = plan.tools.map { it.name }
        assertEquals(names.sorted(), names)
    }

    @Test
    fun `budget clamps tool count`() {
        val ids = (1..80).map { "tool_x$it" }
        val activation = ToolActivationStore(maxActive = 80)
        val registry = registryOf(*ids.toTypedArray())
        ids.forEach { activation.activate(it) }
        val plan = ToolRequestBudget.planDefault(registry, activation)
        assertTrue(plan.tools.size <= ToolRequestBudget.MAX_TOOLS)
        assertTrue(plan.droppedByBudget.isNotEmpty())
    }

    // ── catalog meta-tools behaviour ──────────────────────────────

    @Test
    fun `ToolSearch finds tools by keywords`() = runBlocking {
        val registry = registryOf(
            "GithubCreateIssue", "GithubReadFile", "WebSearch", "ToolSearch"
        )
        val tool = ToolSearchTool(registry)
        val result = tool.execute("""{"query":"github issue"}""")
        assertTrue(result.contains("GithubCreateIssue"))
    }

    @Test
    fun `ToolSearch empty query returns invalid argument`() = runBlocking {
        val result = ToolSearchTool(registryOf("a")).execute("""{"query":""}""")
        assertTrue(result.contains("invalid") || result.contains("query"))
    }

    @Test
    fun `ToolOpen activates tool and returns schema`() = runBlocking {
        val registry = registryOf(
            "GithubCreateIssue", "ToolSearch"
        )
        val activation = ToolActivationStore()
        val result = ToolOpenTool(registry, activation).execute(
            """{"tool_name":"GithubCreateIssue"}"""
        )
        assertTrue(result.contains("ACTIVE"))
        assertTrue(result.contains("GithubCreateIssue"))
        assertEquals(setOf("GithubCreateIssue"), activation.snapshot())
        // joins the very next plan
        val plan = ToolRequestBudget.planDefault(registry, activation)
        assertTrue(plan.tools.map { it.name }.contains("GithubCreateIssue"))
    }

    @Test
    fun `ToolOpen accepts sanitized name variant`() = runBlocking {
        val registry = registryOf("TerminalLinuxBootstrap", "ToolSearch")
        val activation = ToolActivationStore()
        val result = ToolOpenTool(registry, activation).execute(
            """{"tool_name":"terminal_linux_bootstrap"}"""
        )
        assertTrue(result.contains("ACTIVE"))
        assertEquals(setOf("TerminalLinuxBootstrap"), activation.snapshot())
    }

    @Test
    fun `ToolOpen unknown tool returns guidance not crash`() = runBlocking {
        val result = ToolOpenTool(registryOf("ToolSearch"), ToolActivationStore())
            .execute("""{"tool_name":"nope"}""")
        assertTrue(result.contains("not_found") || result.contains("Unknown tool"))
    }

    @Test
    fun `ToolList renders categories with counts`() = runBlocking {
        val registry = registryOf("Read", "GithubCreateIssue", "WebSearch")
        val result = ToolListTool(registry).execute("{}")
        assertTrue(result.contains("Registered tools: 3"))
        assertTrue(result.contains("★"))
    }

    // ── MCP naming ────────────────────────────────────────────────

    @Test
    fun `mcp tool ids are namespaced and collision free`() {
        // v5：Mcp{Server}{Tool}，无分隔符 PascalCase（用户规格：名字里没有 - / _）
        // 服务器名自报大小写原样保留（GitHub → McpGitHub…），工具名逐段首字母大写
        assertEquals(
            "McpGitHubCreateIssue",
            McpToolNaming.toolId("GitHub", "create_issue")
        )
        assertEquals(
            "McpMyServerList",
            McpToolNaming.toolId("My Server", "list")
        )
        assertEquals(
            McpToolNaming.toolId("My Server", "x"),
            McpToolNaming.toolId("my-server", "x")
        )
        assertEquals("Srv", McpToolNaming.slug("!!!"))
    }

    @Test
    fun `mcp server id prefix matches registered tool ids`() {
        // 核查稿 §6.5 回归：指引注入源（app 层 CodeModule 的
        // KitMcpInstructionSource）按 startsWith(prefix) 过滤——前缀必须与
        // 实际注册 id 同源。旧实现手拼 "mcp__<slug>__" 与 v5 id
        // Mcp{Server}{Tool} 永不匹配（6/6 样本失败 → instructions 从不注入）。
        val samples = listOf(
            "github" to "create_issue",
            "search" to "web_search",
            "fs" to "read_file",
            "fs-sandbox" to "list_directory",
            "everything-sandbox" to "echo",
            "memory" to "create_entities"
        )
        for ((server, tool) in samples) {
            val id = McpToolNaming.toolId(server, tool)
            val prefix = McpToolNaming.serverIdPrefix(server)
            assertTrue("prefix $prefix must prefix-match id $id", id.startsWith(prefix))
            assertTrue("prefix must be a strict prefix (tool segment missing)", prefix.length < id.length)
            assertFalse("prefix must not carry v4 separators", prefix.contains("__"))
        }
        // 命名空间收敛：同 slug 服务器的两条工具共享同一前缀
        assertEquals(
            McpToolNaming.serverIdPrefix("My Server"),
            McpToolNaming.serverIdPrefix("my-server")
        )
    }

    @Test
    fun `mcp ids are provider-legal without sanitization`() {
        val id = McpToolNaming.toolId("Fancy Server 2", "do.thing!")
        assertEquals(ToolNameSanitizer.sanitize(id), id)
    }
}
