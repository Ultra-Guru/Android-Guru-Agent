package com.apex.agent.platform.code.ws

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * #785：CodeWorkspaceManager 契约锁 —— 生命周期 / 激活态 / 持久化容错。
 *
 * 模块此前零测试（platform/code-workspace src/test 不存在）。本套件锁死
 * AGENTS.md 持久化纪律在 code-workspace 的全部落点：
 * 1. **原子写**：index.json 落盘走 tmp + renameTo，成功路径无 tmp 残留；
 *    rename 失败（目标被目录占位）走直写兜底，外层兜住不向调用方抛异常；
 * 2. **防御式 IO**：损坏 JSON 折叠为空索引 + 损坏文件隔离留痕
 *    （index.json.corrupt），进程继续可用不崩；
 * 3. **schema 宽容**：未知字段前向兼容（ignoreUnknownKeys），新版本写出的
 *    索引不被旧逻辑拒读；
 * 4. **重启恢复**：activeId 指向现存目录 → 恢复激活；悬空（目录被外部物理
 *    删除）→ 回落列表首个（system 兜底）。
 *
 * 时钟说明：create/activate 读 System.currentTimeMillis（源码无假钟缝可注入），
 * 断言只做非空与 id 形态匹配（hex 后缀正则），不臆造具体时刻。
 */
class CodeWorkspaceManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val baseDir: File get() = File(tmp.root, "ws")
    private val indexDir: File get() = File(tmp.root, "idx")
    private val indexFile: File get() = File(indexDir, "index.json")

    private fun manager(): CodeWorkspaceManager = CodeWorkspaceManager(baseDir, indexDir)

    // ═══ 首启：system 常驻工作区 + 默认激活整个系统 ═══════════════════

    @Test
    fun `first launch registers system workspace and activates it`() {
        val m = manager()

        val list = m.list()
        assertEquals(1, list.size)
        val sys = list[0]
        assertEquals(CodeWorkspaceManager.SYSTEM_ID, sys.workspaceId)
        assertEquals(CodeWorkspaceManager.SYSTEM_NAME, sys.name)
        assertEquals("/", sys.hostRootPath)
        assertNotNull(sys.createdAt)
        // 首启即激活（activate 已落 lastUsedAt 与 activeId）
        assertNotNull(sys.lastUsedAt)
        assertEquals(CodeWorkspaceManager.SYSTEM_ID, m.state.value.activeId)
        assertEquals(sys.workspaceId, m.activeWorkspace()?.workspaceId)
        // CodeWorkspaceRoots 契约：system 根 = /
        assertEquals(File("/"), m.activeRoot())
    }

    // ═══ create：名称校验 / slug / 环境探测 ═════════════════════════

    @Test
    fun `create rejects blank and oversize names`() {
        val m = manager()
        assertNull(m.create(""))
        assertNull(m.create("   "))
        assertNull(m.create("a".repeat(65)))
        // 全部被拒：索引仍只有 system，未留下半成品目录
        assertEquals(listOf(CodeWorkspaceManager.SYSTEM_ID), m.list().map { it.workspaceId })
        assertEquals(0, baseDir.listFiles()!!.size)

        // trim 后 64 字符是合法上界
        val ok = m.create("a".repeat(64))
        assertNotNull(ok)
    }

    @Test
    fun `create trims name, slugifies id and records canonical path`() {
        val m = manager()
        val ws = m.create("  My Build Pipeline 42!  ")!!

        assertEquals("My Build Pipeline 42!", ws.name)
        // slugify：小写化 + 非字母数字/汉字折叠为 "-" + 时间戳 hex 后缀
        assertTrue(
            "id was: ${ws.workspaceId}",
            ws.workspaceId.matches(Regex("^my-build-pipeline-42-[0-9a-f]{1,6}$")),
        )
        assertEquals(File(baseDir, ws.workspaceId).canonicalPath, ws.hostRootPath)
        assertTrue(File(baseDir, ws.workspaceId).isDirectory)
        // 新建空目录 → 探测为「空工作区」，无语言/构建系统
        assertEquals("空工作区", ws.detectedEnvironment)
        assertNull(ws.buildSystem)
        assertTrue(ws.detectedLanguages.isEmpty())
        assertNotNull(ws.createdAt)
        assertNull(ws.lastUsedAt) // create 不隐式激活
        // 进入列表，但激活态不动（仍是 system）
        assertTrue(m.list().any { it.workspaceId == ws.workspaceId })
        assertEquals(CodeWorkspaceManager.SYSTEM_ID, m.state.value.activeId)
    }

    @Test
    fun `create keeps CJK slug, falls back to ws and caps slug length`() {
        val m = manager()
        // 汉字落在 slugify 保留区间（\u4e00-\u9fa5），空白折叠为 "-"
        val cjk = m.create("项目 一号")!!
        assertTrue("id was: ${cjk.workspaceId}", cjk.workspaceId.startsWith("项目-一号-"))

        // 全符号名 → slug 为空 → 兜底 "ws"
        val sym = m.create("!!!")!!
        assertTrue("id was: ${sym.workspaceId}", sym.workspaceId.startsWith("ws-"))

        // 长 slug 截断到 24 字符
        val long = m.create("abcdefghij".repeat(4))!!
        assertTrue("id was: ${long.workspaceId}", long.workspaceId.startsWith("abcdefghijabcdefghijabcd-"))
    }

    // ═══ activate：切换 / 守卫 / lastUsedAt ═════════════════════════

    @Test
    fun `activate switches active root and stamps lastUsedAt`() {
        val m = manager()
        val ws = m.create("alpha")!!
        assertNull(m.activate("ghost"))

        val activated = m.activate(ws.workspaceId)!!
        assertEquals(ws.workspaceId, activated.workspaceId)
        assertNotNull(activated.lastUsedAt)
        assertEquals(File(ws.hostRootPath), m.activeRoot())
        assertEquals(ws.workspaceId, m.state.value.activeId)
        assertEquals(ws.workspaceId, m.activeWorkspace()?.workspaceId)
    }

    @Test
    fun `activate refuses workspace whose directory vanished`() {
        val m = manager()
        val ws = m.create("alpha")!!
        m.activate(ws.workspaceId)
        File(ws.hostRootPath).deleteRecursively()

        assertNull(m.activate(ws.workspaceId))
        // 拒绝是只读判定：激活态保持前值，不清空也不回滚
        assertEquals(ws.workspaceId, m.state.value.activeId)
        assertEquals(File(ws.hostRootPath), m.activeRoot())
    }

    // ═══ delete：守卫 / 自建目录删除 / 导入解绑 ═════════════════════

    @Test
    fun `delete refuses system and unknown ids`() {
        val m = manager()
        assertFalse(m.delete(CodeWorkspaceManager.SYSTEM_ID))
        assertFalse(m.delete("ghost"))
        assertTrue(m.list().any { it.workspaceId == CodeWorkspaceManager.SYSTEM_ID })
    }

    @Test
    fun `delete active self-built workspace removes directory and falls back to system`() {
        val m = manager()
        val alpha = m.create("alpha")!!
        m.activate(alpha.workspaceId)

        assertTrue(m.delete(alpha.workspaceId))
        assertFalse(File(alpha.hostRootPath).exists())
        assertTrue(m.list().none { it.workspaceId == alpha.workspaceId })
        // 删除激活项 → 剩余首个兜底（system）
        assertEquals(CodeWorkspaceManager.SYSTEM_ID, m.state.value.activeId)
        assertEquals(File("/"), m.activeRoot())
    }

    @Test
    fun `delete inactive workspace keeps current active`() {
        val m = manager()
        val a = m.create("alpha")!!
        val b = m.create("beta")!!
        m.activate(b.workspaceId)

        assertTrue(m.delete(a.workspaceId))
        assertFalse(File(a.hostRootPath).exists())
        assertEquals(b.workspaceId, m.state.value.activeId)
        assertEquals(File(b.hostRootPath), m.activeRoot())
    }

    @Test
    fun `delete imported workspace only unbinds index and never touches user dir`() {
        val m = manager()
        val userDir = tmp.newFolder("user-project")
        File(userDir, "precious.txt").writeText("keep")
        val imported = m.importFrom(userDir.canonicalPath, "My Project")!!

        assertTrue(m.delete(imported.workspaceId))
        // 导入型工作区只解绑索引 —— 用户真实目录绝不可删
        assertEquals("keep", File(userDir, "precious.txt").readText())
        assertTrue(m.list().none { it.workspaceId == imported.workspaceId })
    }

    // ═══ importFrom：导入 / 幂等复用 / 名称校验 ══════════════════════

    @Test
    fun `importFrom rejects non-directories`() {
        val m = manager()
        assertNull(m.importFrom(tmp.newFile("not-a-dir").canonicalPath))
        assertNull(m.importFrom(File(tmp.root, "no-such-dir").canonicalPath))
    }

    @Test
    fun `importFrom registers foreign dir with detection and activates it`() {
        val m = manager()
        val dir = tmp.newFolder("gradle-project")
        File(dir, "build.gradle.kts").writeText("plugins {}")
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"x\"")

        val ws = m.importFrom(dir.canonicalPath)!! // displayName 缺省 → 目录名
        assertEquals("gradle-project", ws.name)
        assertTrue(
            "id was: ${ws.workspaceId}",
            ws.workspaceId.startsWith("imported-gradle-project-"),
        )
        assertEquals(dir.canonicalPath, ws.hostRootPath)
        assertEquals("gradle", ws.buildSystem)
        assertEquals(listOf("Kotlin"), ws.detectedLanguages)
        assertEquals("Kotlin · gradle", ws.detectedEnvironment)
        // 导入即激活
        assertEquals(ws.workspaceId, m.state.value.activeId)
        assertEquals(File(dir.canonicalPath), m.activeRoot())
    }

    @Test
    fun `importFrom same directory twice is idempotent reactivation`() {
        val m = manager()
        val dir = tmp.newFolder("dup-project")

        val first = m.importFrom(dir.canonicalPath, "First")!!
        val second = m.importFrom(dir.canonicalPath, "Second")!!

        // 同一物理目录 → 复用同一条目（只激活，不重复建索引、不改名）
        assertEquals(first.workspaceId, second.workspaceId)
        assertEquals("First", m.list().first { it.workspaceId == first.workspaceId }.name)
        assertEquals(1, m.list().count { it.hostRootPath == dir.canonicalPath })
        assertNotNull(second.lastUsedAt)
    }

    @Test
    fun `importFrom validates display name`() {
        val m = manager()
        // 空白显示名 → 回落目录名
        val blank = m.importFrom(tmp.newFolder("plain").canonicalPath, "   ")!!
        assertEquals("plain", blank.name)
        // 超长显示名（未注册的新目录）→ 拒绝
        assertNull(m.importFrom(tmp.newFolder("longname").canonicalPath, "x".repeat(65)))
    }

    // ═══ 持久化：重启恢复 / 原子写 / 损坏容错 / schema 宽容 ══════════

    @Test
    fun `index persists across manager restart and restores active workspace`() {
        val m1 = manager()
        val alpha = m1.create("alpha")!!
        m1.activate(alpha.workspaceId)

        // 新实例（进程重启语义）
        val m2 = manager()
        assertEquals(2, m2.list().size)
        assertEquals(alpha.workspaceId, m2.state.value.activeId)
        assertEquals(File(alpha.hostRootPath), m2.activeRoot())
        assertEquals("alpha", m2.activeWorkspace()?.name)
        assertNotNull(m2.activeWorkspace()?.lastUsedAt)
    }

    @Test
    fun `restart with dangling activeId falls back to first workspace`() {
        val m1 = manager()
        val alpha = m1.create("alpha")!!
        m1.activate(alpha.workspaceId)
        // 目录被外部物理删除（崩溃/清理语义）→ 索引里的 activeId 悬空
        File(alpha.hostRootPath).deleteRecursively()

        val m2 = manager()
        assertEquals(CodeWorkspaceManager.SYSTEM_ID, m2.state.value.activeId)
        assertEquals(File("/"), m2.activeRoot())
    }

    @Test
    fun `persist writes through tmp rename and leaves no tmp litter on success`() {
        val m = manager()
        val alpha = m.create("alpha")!!
        m.activate(alpha.workspaceId)

        // 成功路径：renameTo 收编 tmp —— 不留半成品
        assertTrue(indexFile.exists())
        assertFalse("tmp 必须被 rename 收编", File(indexDir, "index.json.tmp").exists())
        // 落盘内容与内存态一致（合法 JSON + activeId 持久化）
        val raw = indexFile.readText()
        assertTrue(raw.contains(alpha.workspaceId))
        assertTrue(raw.contains("\"activeId\":\"${alpha.workspaceId}\""))
    }

    @Test
    fun `persist survives rename failure without throwing (fallback path)`() {
        val idx = File(tmp.root, "idx").apply { mkdirs() }
        // renameTo 目标被同名目录占位 → rename 必败 → 走直写兜底（对目录
        // writeText 同样失败，被外层 try 折叠）—— 契约是不向上抛异常
        File(idx, "index.json").mkdirs()

        val m = CodeWorkspaceManager(File(tmp.root, "ws"), idx)
        // 不抛 + 内存态照常工作（create/activate 不受磁盘故障拖累）
        val alpha = m.create("alpha")!!
        m.activate(alpha.workspaceId)
        assertEquals(alpha.workspaceId, m.state.value.activeId)
        assertEquals(File(alpha.hostRootPath), m.activeRoot())
    }

    @Test
    fun `corrupt index json quarantines and starts fresh without throwing`() {
        val idx = File(tmp.root, "idx").apply { mkdirs() }
        File(idx, "index.json").writeText("{ this is not ] valid json !!!")

        val m = CodeWorkspaceManager(File(tmp.root, "ws"), idx)
        // 坏索引折叠为空索引 → system 兜底注册，进程继续可用
        assertEquals(listOf(CodeWorkspaceManager.SYSTEM_ID), m.list().map { it.workspaceId })
        assertEquals(CodeWorkspaceManager.SYSTEM_ID, m.state.value.activeId)
        // 损坏文件留痕隔离（不静默丢弃，可人工 salvage）
        assertTrue(File(idx, "index.json.corrupt").exists())
        assertTrue(File(idx, "index.json.corrupt").readText().contains("not ] valid"))
        // 重写后的 index.json 恢复为合法 JSON
        val rewritten = indexFile.readText()
        assertTrue(rewritten.contains(CodeWorkspaceManager.SYSTEM_ID))
        assertTrue(
            kotlinx.serialization.json.Json.parseToJsonElement(rewritten).toString().contains("workspaces"),
        )
    }

    @Test
    fun `index with unknown fields loads (forward-compatible schema tolerance)`() {
        val idx = File(tmp.root, "idx").apply { mkdirs() }
        File(idx, "index.json").writeText(
            """
            {"workspaces":[{"workspaceId":"system","name":"Whole System","hostRootPath":"/",
              "createdAt":1700000000000,"futureField":"x","anotherUnknown":42}],
             "activeId":"system","futureTopLevel":true}
            """.trimIndent(),
        )

        val m = CodeWorkspaceManager(File(tmp.root, "ws"), idx)
        // ignoreUnknownKeys：未知字段不炸旧逻辑
        assertEquals(CodeWorkspaceManager.SYSTEM_ID, m.state.value.activeId)
        assertEquals(File("/"), m.activeRoot())
    }

    // ═══ detectEnvironment：文件标记嗅探矩阵 ════════════════════════

    private fun probe(vararg markers: String, dirs: List<String> = emptyList()): CodeWorkspaceManager.EnvironmentProbe {
        val dir = tmp.newFolder()
        markers.forEach { File(dir, it).writeText("marker") }
        dirs.forEach { File(dir, it).mkdirs() }
        return manager().detectEnvironment(dir)
    }

    @Test
    fun `detectEnvironment sniffs build system markers`() {
        // Gradle：仅 build.gradle（无 settings/app）→ 无语言、只有构建系统
        val gradleOnly = probe("build.gradle")
        assertEquals("gradle", gradleOnly.buildSystem)
        assertTrue(gradleOnly.languages.isEmpty())
        assertEquals("gradle", gradleOnly.summary)

        // Gradle + settings.gradle.kts → Kotlin
        val gradleKt = probe("settings.gradle.kts")
        assertEquals("gradle", gradleKt.buildSystem)
        assertEquals(listOf("Kotlin"), gradleKt.languages)
        assertEquals("Kotlin · gradle", gradleKt.summary)

        // gradle/wrapper 只是目录标记，不算语言
        val wrapperOnly = probe("build.gradle", dirs = listOf("gradle/wrapper"))
        assertEquals("gradle", wrapperOnly.buildSystem)
        assertTrue(wrapperOnly.languages.isEmpty())

        // npm 家族：tsconfig 决定 TypeScript 是否加入
        val npm = probe("package.json")
        assertEquals("npm", npm.buildSystem)
        assertEquals(listOf("JavaScript"), npm.languages)
        assertEquals("JavaScript · npm", npm.summary)
        val npmTs = probe("package.json", "tsconfig.json")
        assertEquals("npm", npmTs.buildSystem)
        assertEquals(listOf("TypeScript", "JavaScript"), npmTs.languages)
        assertEquals("TypeScript · JavaScript · npm", npmTs.summary)

        val pyproject = probe("pyproject.toml")
        assertEquals("pip", pyproject.buildSystem)
        assertEquals(listOf("Python"), pyproject.languages)
        assertEquals("Python · pip", pyproject.summary)

        val matrix = mapOf(
            "requirements.txt" to ("pip" to listOf("Python")),
            "Cargo.toml" to ("cargo" to listOf("Rust")),
            "go.mod" to ("go" to listOf("Go")),
            "pom.xml" to ("maven" to listOf("Java")),
            "CMakeLists.txt" to ("cmake" to listOf("C/C++")),
        )
        matrix.forEach { (marker, expected) ->
            val p = probe(marker)
            assertEquals("buildSystem for $marker", expected.first, p.buildSystem)
            assertEquals("languages for $marker", expected.second, p.languages)
        }

        // Makefile：无语言，仅构建系统
        val make = probe("Makefile")
        assertEquals("make", make.buildSystem)
        assertTrue(make.languages.isEmpty())
        assertEquals("make", make.summary)
    }

    @Test
    fun `detectEnvironment handles flutter, empty and unknown directories`() {
        // pubspec.yaml 独立分支：Dart + flutter
        val flutter = probe("pubspec.yaml")
        assertEquals(listOf("Dart"), flutter.languages)
        assertEquals("flutter", flutter.buildSystem)
        assertEquals("Dart · flutter", flutter.summary)

        // npm 之上叠 pubspec：构建系统不覆盖（when 先命中 npm），语言都收
        val mix = probe("package.json", "pubspec.yaml")
        assertEquals("npm", mix.buildSystem)
        assertEquals(listOf("JavaScript", "Dart"), mix.languages)
        assertEquals("JavaScript · Dart · npm", mix.summary)

        // 空目录 → 明确「空工作区」
        assertEquals("空工作区", probe().summary)

        // 有文件但无标记 / 有 .git → 未知不臆断（git 不是语言）
        val gitDir = tmp.newFolder().apply { File(this, ".git").mkdirs(); File(this, "readme.txt").writeText("x") }
        val gp = manager().detectEnvironment(gitDir)
        assertTrue(gp.languages.isEmpty())
        assertNull(gp.buildSystem)
        assertNull(gp.summary)

        // 非目录 → 全空探测
        val nonDir = manager().detectEnvironment(File(tmp.root, "never-exists"))
        assertNull(nonDir.summary)
        assertNull(nonDir.buildSystem)
        assertTrue(nonDir.languages.isEmpty())
    }

    // ═══ projectStats：代码文件统计 ═════════════════════════════════

    @Test
    fun `projectStats counts code files and skips ignored directories`() {
        val dir = tmp.newFolder()
        File(dir, "a.kt").writeText("line\nline")
        File(dir, "b.py").writeText((1..30).joinToString("\n"))
        File(dir, "notes.txt").writeText("not code")
        File(dir, "sub").mkdirs()
        File(dir, "sub/c.md").writeText("md")
        // 忽略目录名单与源码常量一致（.git/.gradle/build/node_modules/.idea/__pycache__）
        listOf(".git", ".gradle", "build", "node_modules", ".idea", "__pycache__").forEach { ig ->
            File(dir, ig).mkdirs()
            File(dir, "$ig/ignored.kt").writeText("ignored")
        }

        // 3 个代码文件（a.kt / b.py / sub/c.md）；忽略目录不计
        // 行数 2+30+1=33 → 33/1000=0 → 「约 0k 行」
        assertEquals("3 个代码文件 · 约 0k 行", manager().projectStats(dir))
    }

    @Test
    fun `projectStats rounds to k lines and skips oversized files`() {
        val dir = tmp.newFolder()
        File(dir, "big.py").writeText((1..1500).joinToString("\n")) // 1500 行 → 1k
        File(dir, "huge.kt").writeText("x".repeat(1_000_001)) // ≥1MB 不计

        assertEquals("1 个代码文件 · 约 1k 行", manager().projectStats(dir))
    }

    @Test
    fun `projectStats depth cap excludes deeply nested files`() {
        // 6 层目录内的文件可计
        val dir = tmp.newFolder()
        var cur = dir
        repeat(6) { cur = File(cur, "d$it").apply { mkdirs() } }
        File(cur, "inside.kt").writeText("x")
        assertEquals("1 个代码文件 · 约 0k 行", manager().projectStats(dir))

        // 7 层被深度上限剪掉 → 0 个文件 → null
        val dir2 = tmp.newFolder()
        cur = dir2
        repeat(7) { cur = File(cur, "d$it").apply { mkdirs() } }
        File(cur, "too-deep.kt").writeText("x")
        assertNull(manager().projectStats(dir2))
    }

    @Test
    fun `projectStats returns null for non-directories and marker-less trees`() {
        assertNull(manager().projectStats(File(tmp.root, "never-exists")))
        assertNull(manager().projectStats(tmp.newFolder()))
        val notCode = tmp.newFolder()
        File(notCode, "data.bin").writeText("x")
        File(notCode, "note.txt").writeText("x")
        assertNull(manager().projectStats(notCode))
    }
}
