package com.apex.agent.platform.browser

import android.content.Context
import com.apex.agent.core.tools.AgentTool
import com.apex.agent.core.tools.StreamingAgentTool
import com.apex.agent.core.tools.ToolStreamEvent
import com.apex.browser.core.BatchAction
import com.apex.browser.core.BatchActionValidator
import com.apex.browser.core.BrowserScript
import com.apex.browser.core.DomParser
import com.apex.browser.engine.BrowserEngine
import com.apex.browser.engine.BrowserTracer
import com.apex.browser.engine.batchExecute
import com.apex.browser.engine.fullPageScreenshot
import com.apex.browser.engine.snapshotDiff
import com.apex.browser.engine.snapshotFocused
import com.apex.browser.engine.scrollToBoundary
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * 浏览器自动化工具集（对标 Operit 的 BrowserTools）。
 *
 * 2026 裁决最终形态（综合 Qwen 评审）：
 * - 全部工具以语义哈希 [ref]（如 "r_3k9f"）定位元素，替代旧顺序 [bid]。
 * - 每个工具执行前调用 [BrowserEngine.assertAgentControl] 守卫：人工接管期间返回
 *   结构化 SYSTEM_LOCKED JSON（status/reason/hint，见 [guard]）——模型能稳定区分
 *   「可等待恢复的锁定」与「永久失败」，不再靠裸前缀猜语义。
 * - 点击/输入/选择返回动作后验证摘要（URL 变化 / 新增元素数），供 Agent 做下一步决策。
 * - 新增 [select]/[toggle]/[show]/[dialog]/[file_upload] 补齐动作空间与显式握手。
 * - v1.1.0 高级动作空间接入（apex-kit-browser PR #3）：[pressKey]/[hover]/[drag]
 *   键鼠补齐；[extractContent] 四模式结构化抽取；[executeJs] 原生 JS 逃生舱；
 *   [getCookies] 登录态诊断（trace 结果脱敏）；[locate] 文本模糊重锚定（与引擎
 *   内建模糊自愈同源，供 Agent 主动调用）。
 */
class BrowserAgentTools @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val engine: BrowserEngine,
    private val tracer: BrowserTracer,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun argStr(args: String, key: String): String? =
        runCatching { json.decodeFromString<JsonObject>(args)[key]?.jsonPrimitive?.content }.getOrNull()

    private fun argInt(args: String, key: String, default: Int = 0): Int =
        argStr(args, key)?.toIntOrNull() ?: default

    private fun argBool(args: String, key: String, default: Boolean = false): Boolean =
        argStr(args, key)?.toBooleanStrictOrNull() ?: default

    companion object {
        /**
         * #833：BrowserNavigate URL 危险 scheme 拦截 —— 与 IntentTools 的
         * DeepLinkSchemeGuard（#460，DANGEROUS_URI_SCHEMES）同一名单同一纪律
         * 的工具边界防线。
         *
         * 采用危险名单而非白名单：host:port 形态（`example.com:8080/x`，冒号前
         * 是域名）与 mailto: 类链接型 scheme 交由引擎层判定，guard 不越权；
         * 浏览器加载语义下的真实威胁 —— 代码执行（javascript:/vbscript:，
         * WebView loadUrl 直达 evaluateJavascript 语义）、本地文件触达
         * （file:/content:）、组件穿透（intent:）、内嵌数据（data:）—— 在
         * 工具边界结构化拒绝，提示模型改用完整 https:// 链接（可修复拒绝）。
         */
        private val BROWSER_DANGEROUS_URL_SCHEMES = setOf(
            "javascript", "vbscript", "data", "file", "content", "intent"
        )

        /** 纯函数（JVM 可测）：危险 scheme 时返回结构化错误文案，否则 null。 */
        fun navigateUrlGuard(rawUrl: String): String? {
            val trimmed = rawUrl.trim()
            val colon = trimmed.indexOf(':')
            if (colon <= 0) return null // 无 scheme（裸域名 / host:port 首冒号前有域名形态后验）
            val scheme = trimmed.take(colon).lowercase()
            if (!scheme.first().isLetter()) return null // 数字开头（如 "8080:...") 非 scheme
            if (scheme in BROWSER_DANGEROUS_URL_SCHEMES) {
                return "Error: URL scheme '$scheme' is blocked — this tool loads web pages only " +
                    "(http/https). Executable (javascript:/vbscript:), local-file (file:/content:), " +
                    "component-piercing (intent:) and embedded (data:) URIs are rejected at the tool " +
                    "boundary, same policy as DeepLinkTool. Use a full https:// URL."
            }
            return null
        }
    }

    /**
     * 安全加固（清单 11.12）：校验上传文件路径，防路径遍历与越权目录访问。
     * 仅允许指向以下白名单目录及其子目录：Download / DCIM / Pictures / Documents / Movies / Music /
     * 应用私有 cache 与外部 cache。路径含 ".." 或规范化后不在白名单内则返回 null。
     */
    private fun safeUploadPath(raw: String): String? {
        if (raw.isBlank()) return null
        val file = runCatching { java.io.File(raw).canonicalFile }.getOrNull() ?: return null
        val path = file.absolutePath
        if (path.contains("..${java.io.File.separator}") || path.startsWith("..")) return null
        val allowedRoots = listOfNotNull(
            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)?.absolutePath,
            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DCIM)?.absolutePath,
            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES)?.absolutePath,
            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS)?.absolutePath,
            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MOVIES)?.absolutePath,
            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC)?.absolutePath,
            appContext.cacheDir?.absolutePath,
            appContext.externalCacheDir?.absolutePath,
        )
        return if (allowedRoots.any { path == it || path.startsWith("$it${java.io.File.separator}") }) path
        else null
    }

    /**
     * 守卫：人工接管期间拒绝执行。返回结构化 JSON（status=SYSTEM_LOCKED）——
     * reason 为引擎锁定原因原文，hint 给 Agent 可执行指引（等待 BrowserShow
     * 展开确认人类完成 / 先做其他任务稍后重试）。结构化返回让模型能稳定区分
     * 「可等待恢复的锁定」与「永久失败」，不再靠裸文本前缀猜语义。
     */
    private fun guard(engine: BrowserEngine): String? = try {
        engine.assertAgentControl()
        null
    } catch (e: BrowserEngine.HandoffLockedException) {
        buildJsonObject {
            put("status", "SYSTEM_LOCKED")
            put("reason", e.message ?: "human handoff in progress")
            put("hint", "用户正在浮窗中人工操作，自动化工具已锁定。请等待 BrowserShow 展开确认用户完成，或改做其他任务，稍后重试。")
        }.toString()
    }

    /** 跳转到 URL（支持 wait_for 元素等待 + 超时兜底） */
    val navigate = object : StreamingAgentTool {
        override val id = "BrowserNavigate"
        override val name = "BrowserNavigate"
        override val description =
            "在内置浏览器中打开 URL 并加载页面（支持 JS 渲染），供后续点击/输入等**真实自动化操作**使用。可指定 wait_for 等待某个 CSS 选择器出现，避免拿到骨架页。" +
                "定位纪律：本工具族只用于需要真实操作网页的任务（登录、填表、下单、过验证码）；" +
                "查资料用 WebSearch/WebFetch；读代码/仓库用 GithubSearchCode/GithubReadFile；GitHub 仓库改动用 CodeGitRun（git 命令）+ GithubCreatePullRequest——不要用浏览器点网页来完成这些。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "url":{"type":"string","description":"目标网址，可带或不带 http(s) 前缀"},
                "new_tab":{"type":"boolean","description":"是否在新标签打开，默认 false"},
                "wait_for":{"type":"string","description":"可选 CSS 选择器，等待该元素出现后再返回（如 .search-results）"},
                "timeout_ms":{"type":"integer","description":"加载/等待超时毫秒，默认 15000"}
            },
            "required":["url"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val url = argStr(arguments, "url") ?: return "Error: 缺少 url 参数"
            // #833：scheme 白名单（javascript:/file:/content:/intent:/data: 拒绝）
            navigateUrlGuard(url)?.let { return it }
            val newTab = argBool(arguments, "new_tab")
            val waitFor = argStr(arguments, "wait_for")
            val timeout = argInt(arguments, "timeout_ms", 15000)
            val nav = if (newTab) {
                // 新标签：先建空标签，再由 navigate 统一负责加载 + waitFor 等待 + 超时兜底
                engine.newTab(null)
                engine.navigate(url, waitFor, timeout.toLong())
            } else {
                engine.navigate(url, waitFor, timeout.toLong())
            }
            val snap = engine.snapshot()
            val warn = if (nav.timedOut) "\n⚠ 页面加载超时（15s），以下为当前已渲染状态。" else ""
            return "已打开 $url${warn}\n${snap.domSummary}"
        }

        override fun executeStream(arguments: String): Flow<ToolStreamEvent> = callbackFlow {
            val guardMsg = guard(engine)
            if (guardMsg != null) { send(ToolStreamEvent.Error(guardMsg)); close(); return@callbackFlow }
            val url = argStr(arguments, "url")
            if (url == null) { send(ToolStreamEvent.Error("Error: 缺少 url 参数")); close(); return@callbackFlow }
            // #833：scheme 白名单（与 execute 同一口径，流式路径不旁路）
            navigateUrlGuard(url)?.let { blocked ->
                send(ToolStreamEvent.Error(blocked)); close(); return@callbackFlow
            }
            val newTab = argBool(arguments, "new_tab")
            val waitFor = argStr(arguments, "wait_for")
            val timeout = argInt(arguments, "timeout_ms", 15000)
            if (newTab) engine.newTab(null)
            val nav = engine.navigate(url, waitFor, timeout.toLong()) { p, phase ->
                trySend(ToolStreamEvent.Progress(percent = p.toFloat(), message = phase))
            }
            val snap = engine.snapshot()
            val warn = if (nav.timedOut) "\n⚠ 页面加载超时（15s），以下为当前已渲染状态。" else ""
            val result = "已打开 $url${warn}\n${snap.domSummary}"
            send(ToolStreamEvent.Output(result))
            send(ToolStreamEvent.Complete(result))
            close()
            awaitClose {}
        }
    }

    /** 抓取当前页面 DOM 结构化快照（ref 稳定引用） */
    val snapshot = object : AgentTool {
        override val id = "BrowserSnapshot"
        override val name = "BrowserSnapshot"
        override val description =
            "获取当前页面的结构化快照：可交互元素列表（带稳定 ref，如 r_3k9f）与页面概要。Agent 应先调用本工具了解页面，再用 ref 操作元素。" +
            "可用 focus 指定剪枝策略：form（仅表单元素）/ content（仅文本链接标题）/ 不填或 all（全部交互元素）。" +
            "token_budget 控制摘要字符预算（默认 1600；复杂表单/需要更多元素时可调大到 3000）。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "focus":{"type":"string","description":"剪枝策略: all(默认,全交互元素) | form(仅表单输入) | content(仅文本/链接/标题)"},
                "token_budget":{"type":"integer","description":"摘要字符预算，默认 1600（400..4000）；元素被折叠过多时调大"},
                "mode":{"type":"string","enum":["full","focused","diff"],"description":"v2.1.0 增量模式：full=整页（默认，零漂移）；focused=只采集 root_selector 子树；diff=与 base_doc_id 基准的增量（added/removed/updated）"},
                "root_selector":{"type":"string","description":"mode=focused 必填：子树根选择器"},
                "base_doc_id":{"type":"string","description":"mode=diff 必填：基准快照的 doc_id（上次快照返回值里取）"}
            }
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val focus = argStr(arguments, "focus")?.lowercase()
            val strategy = when (focus) {
                "form" -> DomParser.SnapshotStrategy.FORM_FIELDS
                "content" -> DomParser.SnapshotStrategy.CONTENT_SUMMARY
                else -> DomParser.SnapshotStrategy.INTERACTIVE_ONLY
            }
            val budget = argInt(arguments, "token_budget", 1600).coerceIn(400, 4000)
            // v2.1.0 增量上下文：focused/diff 模式（评审 A5/P1）——只把必要结构化信息
            // 与变化部分交给模型，不再反复传全页。基准缓存按 docId 键控，文档切换即失效。
            when (argStr(arguments, "mode")?.lowercase()) {
                "focused" -> {
                    val root = argStr(arguments, "root_selector")
                        ?: return "Error: mode=focused 需要 root_selector（子树根选择器）"
                    val snap = engine.snapshotFocused(root, tokenBudget = budget, strategy = strategy)
                        ?: return "(无激活标签页)"
                    val dialogNote = engine.lastDialog?.let { "\n💬 页面弹出对话: $it" } ?: ""
                    return snap.domSummary + "\n(doc_id=${snap.docId}——后续动作可带 expected_doc_id 做 STALE 校验)$dialogNote"
                }
                "diff" -> {
                    val base = argStr(arguments, "base_doc_id")
                        ?: return "Error: mode=diff 需要 base_doc_id（上次快照返回的 doc_id）"
                    return BrowserAsyncTools.renderDiff(engine.snapshotDiff(base, tokenBudget = budget, strategy = strategy))
                }
            }
            val snap = engine.snapshot(tokenBudget = budget, strategy = strategy)
            val dialogNote = engine.lastDialog?.let { "\n💬 页面弹出对话: $it" } ?: ""
            return if (snap.interactiveCount == 0) "(当前页面无可交互元素或尚未加载)$dialogNote"
            else snap.domSummary + dialogNote
        }
    }

    /** 读取浏览器网络请求日志（#18 fetch/xhr 监控；v1.1.0 支持 URL 子串过滤） */
    val networkLog = object : AgentTool {
        override val id = "BrowserNetworkLog"
        override val name = "BrowserNetworkLog"
        override val description =
            "读取内置浏览器已发生的网络请求（fetch / XMLHttpRequest）日志，含 method / url / status。" +
                "可用 url_contains 按 URL 子串过滤（如 api、graphql），快速定位数据接口。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "limit":{"type":"integer","description":"返回最近 N 条，默认 50"},
                "url_contains":{"type":"string","description":"可选，仅保留 URL 包含该子串的请求（忽略大小写）"}
            }
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val limit = argInt(arguments, "limit", 50)
            val urlContains = argStr(arguments, "url_contains")
            val logs = engine.networkLog(limit, urlContains)
            if (logs.isEmpty()) return "(暂无网络请求记录，可能页面尚未发起 fetch/xhr，或 url_contains 过滤后为空)"
            return logs.joinToString("\n") { e ->
                val m = e["method"] ?: "-"; val u = e["url"] ?: "-"; val s = e["status"] ?: 0
                "[$m] $u -> $s"
            }
        }
    }

    /** 读取最近一次文件下载记录（#14） */
    val downloadList = object : AgentTool {
        override val id = "BrowserDownloadList"
        override val name = "BrowserDownloadList"
        override val description =
            "读取内置浏览器最近一次触发的文件下载记录（文件名 / 来源 URL）。网页触发下载后，可用本工具确认下载已发起，再结合系统\"下载\"目录读取文件内容。"
        override val parametersSchema = """{"type":"object","properties":{}}"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val d = engine.lastDownload ?: return "(暂无下载记录)"
            return "已发起下载：\n文件名: ${d.fileName}\n来源: ${d.url}\n下载ID: ${d.downloadId}\n" +
                "保存位置: 系统 Download 目录。下载完成后可在 DownloadManager 查询状态。"
        }
    }

    /** 按 ref 物理触摸点击元素（DOM 定位 → dispatchTouchEvent，抗 isTrusted 校验） */
    val click = object : AgentTool {
        override val id = "BrowserClick"
        override val name = "BrowserClick"
        override val description =
            "点击页面元素（由 BrowserSnapshot 给出的 ref 定位）。采用物理触摸注入，比坐标更可靠，适用于按钮/链接/选项/勾选框等。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{"ref":{"type":"string","description":"BrowserSnapshot 返回的元素稳定引用，如 r_3k9f"}},
            "required":["ref"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val ref = argStr(arguments, "ref") ?: return "Error: 缺少 ref 参数"
            val st = engine.clickElement(ref)
            return st.toText() + "\n建议：执行 BrowserSnapshot 获取最新页面状态。"
        }
    }

    /** 向输入框填充文本 */
    val input = object : AgentTool {
        override val id = "BrowserInput"
        override val name = "BrowserInput"
        override val description =
            "向某输入框（BrowserSnapshot 给出的 ref）填入文本，适用于搜索框、表单等。会触发 input/change 事件。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "ref":{"type":"string","description":"输入框元素的稳定引用"},
                "text":{"type":"string","description":"要填入的文本"}
            },
            "required":["ref","text"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val ref = argStr(arguments, "ref") ?: return "Error: 缺少 ref 参数"
            val text = argStr(arguments, "text") ?: return "Error: 缺少 text 参数"
            val st = engine.inputText(ref, text)
            return st.toText()
        }
    }

    /** <select> 下拉选择 */
    val select = object : AgentTool {
        override val id = "BrowserSelect"
        override val name = "BrowserSelect"
        override val description =
            "在下拉框（ref 定位）中选择选项：默认按 option 的 value 匹配，by_text=true 时按可见文本匹配。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "ref":{"type":"string","description":"select 元素的稳定引用"},
                "value":{"type":"string","description":"要选中的 option 的 value 或可见文本"},
                "by_text":{"type":"boolean","description":"true 时按可见文本匹配，默认 false 按 value"}
            },
            "required":["ref","value"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val ref = argStr(arguments, "ref") ?: return "Error: 缺少 ref"
            val value = argStr(arguments, "value") ?: return "Error: 缺少 value"
            val byText = argBool(arguments, "by_text")
            val st = engine.selectOption(ref, value, byText)
            return st.toText()
        }
    }

    /** checkbox / radio 切换（物理触摸点击） */
    val toggle = object : AgentTool {
        override val id = "BrowserToggle"
        override val name = "BrowserToggle"
        override val description = "切换勾选框 / 单选框（ref 定位），返回切换后状态。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{"ref":{"type":"string","description":"checkbox/radio 元素的稳定引用"}},
            "required":["ref"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val ref = argStr(arguments, "ref") ?: return "Error: 缺少 ref"
            val st = engine.toggle(ref)
            return st.toText()
        }
    }

    /** 滚动页面（支持无限滚动检测 + 边界直达） */
    val scroll = object : StreamingAgentTool {
        override val id = "BrowserScroll"
        override val name = "BrowserScroll"
        override val description =
            "在页面内滚动。delta_y 为正向下、为负向上；wait_for_new=true 时检测无限滚动新内容加载。" +
                "to 参数一步到边界：bottom（滚到底部，触发无限滚动加载/看页脚）或 top（回顶部）——超长页面优先用 to，delta_y 有单次上限。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "delta_y":{"type":"integer","description":"滚动像素，正向下负向上，默认 400（to 存在时忽略）"},
                "to":{"type":"string","enum":["top","bottom"],"description":"一步滚到边界：bottom 到底/top 回顶（优先于 delta_y）"},
                "wait_for_new":{"type":"boolean","description":"是否在滚动后等待新内容加载并报告新增元素数"}
            }
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val to = argStr(arguments, "to")?.lowercase()
            if (to == "top" || to == "bottom") {
                val ok = engine.scrollToBoundary(to == "bottom")
                return if (ok) "已滚动到页面${if (to == "bottom") "底部" else "顶部"}（无限滚动页可再用 BrowserWaitFor(network_idle) 或 wait_for_new 确认新内容）"
                else "Error: 无法滚动（无激活标签页）"
            }
            val dy = argInt(arguments, "delta_y", 400)
            val waitNew = argBool(arguments, "wait_for_new")
            val r = engine.scroll(dy, waitNew)
            return if (r.newElementsDetected > 0) "已滚动 $dy 像素，检测到新增 ${r.newElementsDetected} 个元素，建议重新 snapshot"
            else "已滚动 $dy 像素"
        }

        override fun executeStream(arguments: String): Flow<ToolStreamEvent> = callbackFlow {
            val guardMsg = guard(engine)
            if (guardMsg != null) { send(ToolStreamEvent.Error(guardMsg)); close(); return@callbackFlow }
            val to = argStr(arguments, "to")?.lowercase()
            if (to == "top" || to == "bottom") {
                val ok = engine.scrollToBoundary(to == "bottom")
                val msg = if (ok) "已滚动到页面${if (to == "bottom") "底部" else "顶部"}" else "Error: 无法滚动（无激活标签页）"
                send(ToolStreamEvent.Output(msg)); send(ToolStreamEvent.Complete(msg)); close(); awaitClose {}
                return@callbackFlow
            }
            val dy = argInt(arguments, "delta_y", 400)
            val waitNew = argBool(arguments, "wait_for_new")
            val r = engine.scroll(dy, waitNew) { p, phase -> trySend(ToolStreamEvent.Progress(percent = p.toFloat(), message = phase)) }
            val result = if (r.newElementsDetected > 0) "已滚动 $dy 像素，检测到新增 ${r.newElementsDetected} 个元素，建议重新 snapshot"
            else "已滚动 $dy 像素"
            send(ToolStreamEvent.Output(result))
            send(ToolStreamEvent.Complete(result))
            close()
            awaitClose {}
        }
    }

    /** 整页/视口截图（PNG base64；v1.7.0 增 full_page 全页拼接模式） */
    val screenshot = object : StreamingAgentTool {
        override val id = "BrowserScreenshot"
        override val name = "BrowserScreenshot"
        override val description =
            "对当前浏览器页面截图，返回 PNG 的 base64。默认视口截图（验证码 / 局部控件足够）；" +
                "full_page=true 时滚动分段拼接整页（v1.7.0，上限 5 屏，sticky 顶栏会在每段重复——" +
                "Canvas 快照式全页截图的固有形态）。供视觉模型理解渲染效果或整页版式审查。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "full_page":{"type":"boolean","description":"true 时截整页（滚动分段拼接，上限 5 屏），默认 false 视口截图"}
            }
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val fullPage = argBool(arguments, "full_page")
            val bytes = if (fullPage) engine.fullPageScreenshot()
                else engine.screenshot()
                ?: return "Error: 无法截图（无激活页面）"
            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            return "data:image/png;base64,$b64"
        }

        override fun executeStream(arguments: String): Flow<ToolStreamEvent> = callbackFlow {
            val guardMsg = guard(engine)
            if (guardMsg != null) { send(ToolStreamEvent.Error(guardMsg)); close(); return@callbackFlow }
            val fullPage = argBool(arguments, "full_page")
            val bytes = if (fullPage) {
                engine.fullPageScreenshot { p, phase -> trySend(ToolStreamEvent.Progress(percent = p.toFloat(), message = phase)) }
            } else {
                engine.screenshot { p, phase -> trySend(ToolStreamEvent.Progress(percent = p.toFloat(), message = phase)) }
            } ?: run { send(ToolStreamEvent.Error("Error: 无法截图（无激活页面）")); close(); return@callbackFlow }
            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            val result = "data:image/png;base64,$b64"
            send(ToolStreamEvent.Output(result))
            send(ToolStreamEvent.Complete(result))
            close()
            awaitClose {}
        }
    }

    /** 展开/收起浮窗，进入/退出人工接管（显式握手） */
    val show = object : AgentTool {
        override val id = "BrowserShow"
        override val name = "BrowserShow"
        override val description =
            "展开内置浏览器浮窗，进入人工接管模式（用于登录/过验证码）。人类完成后应点击浮窗上的「我已完成操作」交还 Agent。expand=false 收起浮窗。" +
                "接管期间全部 browser_* 自动化工具返回 SYSTEM_LOCKED（结构化 JSON：status/reason/hint）——这是可等待恢复的锁定，不是失败；交还后自动解锁。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{"expand":{"type":"boolean","description":"true 展开并进入接管，false 收起，默认 true"}}
        }"""
        override suspend fun execute(arguments: String): String {
            val expand = argBool(arguments, "expand", true)
            return if (expand) {
                engine.enterHandoffMode()
                "已展开浮窗并进入人工接管。Agent 自动化工具已锁定，等待人类点击「我已完成操作」。"
            } else {
                engine.completeHandoff()
                "已收起浮窗并交还 Agent。已自动持久化 Cookie 并刷新快照。"
            }
        }
    }

    /** 文件上传：Agent 指定本地文件路径完成 <input type=file> */
    val fileUpload = object : AgentTool {
        override val id = "BrowserFileUpload"
        override val name = "BrowserFileUpload"
        override val description =
            "在文件选择对话框挂起时，由 Agent 提供本地文件路径完成上传。若未处于等待状态，需先用 BrowserShow 让人手动选择。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{"path":{"type":"string","description":"本地文件绝对路径"}}
        }"""
        override suspend fun execute(arguments: String): String {
            val path = argStr(arguments, "path") ?: return "Error: 缺少 path"
            // 安全加固（清单 11.12）：校验路径，防路径遍历（../ 越界）与越权目录访问
            val safe = safeUploadPath(path) ?: return "Error: 路径不合法或超出允许目录（${path}）"
            val uri = android.net.Uri.fromFile(java.io.File(safe))
            return if (engine.respondFileChooser(uri)) "已注入文件: $safe"
            else "当前没有等待中的文件选择对话框，请用 BrowserShow 让人手动选择。"
        }
    }

    /** 全部浏览器工具 */
    /** 导出最近 N 步浏览器操作 trace（P1 #9 可观测性） */
    val debugDump = object : AgentTool {
        override val id = "BrowserDebugDump"
        override val name = "BrowserDebugDump"
        override val description =
            "导出最近 N 步浏览器工具调用的完整 trace（工具名/参数/结果/耗时/URL/状态），用于调试 Agent 行为。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{"limit":{"type":"integer","description":"导出最近多少步，默认 20，最大 100"}}
        }"""
        override suspend fun execute(arguments: String): String {
            val limit = argInt(arguments, "limit", 20).coerceIn(1, 100)
            val lines = tracer.recent(limit).mapIndexed { i, e ->
                "[${i + 1}] ${e.timestamp} ${e.tool}\n   参数: ${e.params}\n   结果: ${e.resultSummary}\n   耗时: ${e.durationMs}ms | url=${e.url} | 状态=${e.state}"
            }
            return if (lines.isEmpty()) "(暂无 trace 记录)" else lines.joinToString("\n\n")
        }
    }

    /** 生成压缩的浏览器任务进度摘要（P1 #8 上下文窗口管理轻量版） */
    val contextSummary = object : AgentTool {
        override val id = "BrowserContextSummary"
        override val name = "BrowserContextSummary"
        override val description =
            "生成浏览器任务进度压缩摘要：最近 3 步保留详情，更早步骤压缩为单行。用于多步任务中控制上下文体积。"
        override val parametersSchema = """{"type":"object","properties":{}}"""
        override suspend fun execute(arguments: String): String = tracer.contextSummary()
    }

    /**
     * trace 包装：所有浏览器工具经此包装，统一记录可观测性（P1 #9）。
     * 在 guard 之后、实际执行前后记录，覆盖成功/锁定/异常三种结果。
     */
    private class TracedTool(
        private val delegate: AgentTool,
        private val engine: BrowserEngine,
        private val tracer: BrowserTracer,
    ) : AgentTool {
        override val id get() = delegate.id
        override val name get() = delegate.name
        override val description get() = delegate.description
        override val parametersSchema get() = delegate.parametersSchema

        override suspend fun execute(arguments: String): String {
            val start = System.currentTimeMillis()
            val loggedParams = sanitizeParams(delegate.id, arguments) // 入 trace 前脱敏敏感字段
            return try {
                val result = delegate.execute(arguments)
                tracer.record(delegate.id, loggedParams, sanitizeResult(delegate.id, result),
                    System.currentTimeMillis() - start, engine.activeTab()?.url, engine.currentState.name)
                result
            } catch (e: Throwable) {
                tracer.record(delegate.id, loggedParams, "ERROR: ${e.message?.take(160)}",
                    System.currentTimeMillis() - start, engine.activeTab()?.url, engine.currentState.name)
                throw e
            }
        }
    }

    /** 日期/时间输入：HTML input[type=date|time|datetime-local] 的 value 为 ISO 字符串（如 2026-08-13 / 14:30） */
    val dateInput = object : AgentTool {
        override val id = "BrowserDateInput"
        override val name = "BrowserDateInput"
        override val description =
            "为日期/时间类输入框（input[type=date|time|datetime-local]，BrowserSnapshot 给出的 ref）设置值。" +
            "value 使用 ISO 格式：date 为 YYYY-MM-DD，time 为 HH:MM，datetime-local 为 YYYY-MM-DDTHH:MM。会触发 input/change 事件。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "ref":{"type":"string","description":"日期/时间输入框元素的稳定引用"},
                "value":{"type":"string","description":"ISO 格式的日期/时间值，如 2026-08-13 或 14:30"}
            },
            "required":["ref","value"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val ref = argStr(arguments, "ref") ?: return "Error: 缺少 ref 参数"
            val value = argStr(arguments, "value") ?: return "Error: 缺少 value 参数"
            // 复用通用文本输入通道设置 value（日期输入本质即设置 ISO 字符串值 + 触发事件）
            val st = engine.inputText(ref, value)
            return st.toText()
        }
    }

    /**
     * 可观测性脱敏（清单 11.8）：入 trace 的参数屏蔽敏感字段明文。
     * - BrowserInput 的 text（可能是密码/Token）
     * - BrowserSelect 的 value、BrowserFileUpload 的 path（路径含用户名等）
     * 仅替换值，保留字段名与结构，便于排障又不泄露敏感信息。
     */
    companion object {
        private fun sanitizeParams(toolId: String, args: String): String {
        val redact = { key: String ->
            args.replace(Regex("\"$key\"\\s*:\\s*\"[^\"]*\""), "\"$key\":\"***\"")
        }
        return when (toolId) {
            "BrowserInput" -> redact("text")
            "BrowserSelect" -> redact("value")
            "BrowserFileUpload" -> redact("path")
            "BrowserWaitFor" -> redact("value")
            // 批量动作里的 text/value 字段同样可能含敏感输入（数组元素内嵌字段，
            // 同一正则按字段名匹配即可覆盖）
            "BrowserBatchActions" -> redact("text").replace(Regex("\"value\"\\s*:\\s*\"[^\"]*\""), "\"value\":\"***\"")
            else -> args
        }.take(400)
        }

        /** 可观测性结果脱敏（v1.1.0）：BrowserGetCookies 的返回值含会话凭据，
         *  只记长度指纹不记明文，与参数脱敏同源（清单 11.8）。 */
        private fun sanitizeResult(toolId: String, result: String): String = when (toolId) {
            "BrowserGetCookies" -> "(${result.length} 字符 Cookie，已屏蔽)"
            else -> result.take(200)
        }
    }

    /** 独立条件等待：点击/提交后的异步内容到达（SPA 刷新、搜索结果、登录跳转）。 */
    val waitFor = object : AgentTool {
        override val id = "BrowserWaitFor"
        override val name = "BrowserWaitFor"
        override val description =
            "等待页面异步变化成立后再继续：selector（CSS 选择器出现）/ text（页面文本包含子串）/ url（URL 包含子串，SPA 路由即时）/" +
                "element_gone（选择器从 DOM 消失，弹窗/加载态收起）/ text_gone（文本消失，如「加载中…」）/ " +
                "network_idle（在途 fetch/xhr 归零，连续 2 次判定）/ selector_count（命中数满足谓词，如 'li.item >= 10' 或 '.result 5'）。" +
                "点击/提交后内容异步到达时用它替代盲 sleep，返回是否命中与耗时。"
        override val parametersSchema = """{"type":"object","properties":{"mode":{"type":"string","enum":["selector","text","url","element_gone","text_gone","network_idle","selector_count"],"description":"等待条件类型"},"value":{"type":"string","description":"selector/text/url 的子串；element_gone/text_gone 的消失目标；network_idle 留空；selector_count 为 '<选择器> <算子><N>' 如 'li.item >= 10'"},"timeout_ms":{"type":"integer","description":"超时毫秒数，默认 10000，上限 60000"}},"required":["mode"]}"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val mode = argStr(arguments, "mode")?.lowercase()
                ?: return "Error: 缺少 mode 参数（selector|text|url|element_gone|text_gone|network_idle|selector_count）"
            // network_idle 无条件值；其余模式必须带 value
            val value = when {
                argStr(arguments, "value") != null -> argStr(arguments, "value")!!
                mode == "network_idle" -> ""
                else -> return "Error: 缺少 value 参数"
            }
            val timeout = argInt(arguments, "timeout_ms", 10_000).toLong()
            val outcome = engine.waitForCondition(mode, value, timeout)
            return if (outcome.matched) {
                "✅ ${outcome.detail}（${outcome.elapsedMs}ms）"
            } else {
                "⏱ ${outcome.detail}（未命中，页面可能仍需更久或条件写错）"
            }
        }
    }

    /** 页面类型推断：一次信号采集 → 类型 + 动作建议，帮模型先建页面心智模型。 */
    val pageType = object : AgentTool {
        override val id = "BrowserPageType"
        override val name = "BrowserPageType"
        override val description =
            "推断当前页面类型（auth 登录 / form 表单 / article 文章 / video 视频 / search 搜索 / list 列表 / portal 门户 / generic）" +
                "并给出该类型的建议动作与 focus 策略。多步任务开始时先调它再决定 snapshot 策略，省 token 又准。"
        override val parametersSchema = """{"type":"object","properties":{}}"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val info = engine.pageType()
            return buildString {
                appendLine("页面类型：${info.type}")
                appendLine("建议：${info.hint}")
                if (info.signals.isNotEmpty()) {
                    appendLine("信号：" + info.signals.entries.joinToString(", ") { "${it.key}=${it.value}" })
                }
            }.trim()
        }
    }

    // ═════════ v1.1.0 高级动作空间（键鼠 / 抽取 / 逃生舱 / 锚定） ═════════

    /** 键盘事件注入：enter 触发表单隐式提交，tab/escape/方向键导航（v1.1.0） */
    val pressKey = object : AgentTool {
        override val id = "BrowserPressKey"
        override val name = "BrowserPressKey"
        override val description =
            "向当前聚焦元素派发键盘事件（keydown/keypress/keyup）。支持键名：enter / tab / escape / " +
                "backspace / delete / arrowup / arrowdown / arrowleft / arrowright / pageup / pagedown / " +
                "home / end / space，或任意单字符。enter 携带表单隐式提交语义（等效点提交按钮）。" +
                "适合：搜索框输入后回车、表单 Tab 切换、ESC 关弹窗。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{"key":{"type":"string","description":"键名，如 enter / escape / a / 0"}},
            "required":["key"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val key = argStr(arguments, "key")?.trim()?.lowercase()
                ?: return "Error: 缺少 key 参数"
            if (key.isEmpty()) return "Error: key 参数不能为空"
            val st = engine.pressKey(key)
            return st.toText()
        }
    }

    /** 悬停：驱动下拉菜单、tooltip 与 :hover 样式（v1.1.0） */
    val hover = object : AgentTool {
        override val id = "BrowserHover"
        override val name = "BrowserHover"
        override val description =
            "把鼠标悬停到指定元素（BrowserSnapshot 给出的 ref），触发 mouseover/mousemove 事件序列。" +
                "用于展开悬停式下拉菜单/导航栏、显示 tooltip；悬停展开菜单后应重新 snapshot 获取新元素。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{"ref":{"type":"string","description":"目标元素的稳定引用"}},
            "required":["ref"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val ref = argStr(arguments, "ref") ?: return "Error: 缺少 ref 参数"
            val st = engine.hover(ref)
            return st.toText() + "\n提示：若悬停展开了菜单，请重新 BrowserSnapshot 获取新元素。"
        }
    }

    /** 触摸拖拽：滑块验证、排序、拖放（v1.1.0） */
    val drag = object : AgentTool {
        override val id = "BrowserDrag"
        override val name = "BrowserDrag"
        override val description =
            "从 from_ref 元素中心拖拽到 to_ref 元素中心（触摸事件线性插值，默认 14 步）。" +
                "用于滑块验证码、列表排序、看板卡片移动、拖放等交互。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "from_ref":{"type":"string","description":"拖拽起点元素的稳定引用"},
                "to_ref":{"type":"string","description":"拖拽终点元素的稳定引用"},
                "steps":{"type":"integer","description":"插值步数，默认 14（4-40）"}
            },
            "required":["from_ref","to_ref"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val from = argStr(arguments, "from_ref") ?: return "Error: 缺少 from_ref 参数"
            val to = argStr(arguments, "to_ref") ?: return "Error: 缺少 to_ref 参数"
            val steps = argInt(arguments, "steps", 14)
            val st = engine.drag(from, to, steps)
            return st.toText()
        }
    }

    /** 结构化内容抽取：正文/表格/链接/元信息四模式（v1.1.0） */
    val extractContent = object : AgentTool {
        override val id = "BrowserExtractContent"
        override val name = "BrowserExtractContent"
        override val description =
            "从当前页面直接抽取结构化内容并返回 JSON，无需二次 snapshot 自己拼。四模式：" +
                "article（正文：标题/URL/字数/全文文本，适合阅读类页面）/ tables（全部表格数据，适合数据页）/ " +
                "links（链接清单）/ meta（页面元信息）。读页面内容优先用它而非 snapshot（后者面向交互元素）。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{"mode":{"type":"string","enum":["article","tables","links","meta"],"description":"抽取模式，默认 article"}}
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val mode = when (argStr(arguments, "mode")?.lowercase()) {
                "tables" -> BrowserScript.ExtractMode.TABLES
                "links" -> BrowserScript.ExtractMode.LINKS
                "meta" -> BrowserScript.ExtractMode.META
                else -> BrowserScript.ExtractMode.ARTICLE
            }
            val raw = engine.extractContent(mode)
                ?: return "(抽取失败或页面无内容——可能页面尚未加载完成)"
            return raw.ifBlank { "(该模式下页面无可用内容)" }
        }
    }

    /** 原生 JS 逃生舱：长尾页面逻辑的兜底手段（v1.1.0） */
    val executeJs = object : AgentTool {
        override val id = "BrowserExecuteJs"
        override val name = "BrowserExecuteJs"
        override val description =
            "在当前页面执行任意 JavaScript 并返回结果的字符串形式（逃生舱）。仅当 browser_* 动作空间" +
                "覆盖不到时使用（如自定义组件协议、滚动容器内精确滚动、读取页面全局变量）。" +
                "脚本异常或超时返回提示。优先用语义化工具（click/input/extract_content）。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "script":{"type":"string","description":"要执行的 JS 表达式或 IIFE，返回值会被字符串化"},
                "timeout_ms":{"type":"integer","description":"超时毫秒，默认 8000，上限 30000"}
            },
            "required":["script"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val script = argStr(arguments, "script") ?: return "Error: 缺少 script 参数"
            if (script.length > 50_000) return "Error: script 过长（${script.length} 字符，上限 50000）"
            val timeout = argInt(arguments, "timeout_ms", 8_000).toLong().coerceIn(1_000, 30_000)
            val result = engine.executeJavaScript(script, timeout)
                ?: return "(脚本执行失败——可能超时（${timeout}ms）、语法错误或抛异常；建议拆小验证)"
            return result.ifBlank { "(执行成功，无返回值)" }
        }
    }

    /** 读取 Cookie：登录态诊断与跨标签验证（v1.1.0；trace 结果脱敏） */
    val getCookies = object : AgentTool {
        override val id = "BrowserGetCookies"
        override val name = "BrowserGetCookies"
        override val description =
            "读取指定 URL（默认当前页）的 Cookie，返回 k1=v1; k2=v2 形式。用于登录态诊断" +
                "（如确认登录后 session cookie 是否已写入）与页面状态验证。注意：值含敏感凭据，不要原样外传。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{"url":{"type":"string","description":"目标 URL，默认当前页面"}}
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val url = argStr(arguments, "url")
            val cookies = engine.getCookies(url)
                ?: return "(无法读取 Cookie——无激活页面或 CookieManager 不可用)"
            return cookies.ifBlank { "(该 URL 当前无 Cookie)" }
        }
    }

    /** 文本模糊查找元素：ref 失配时主动重锚定（v1.1.0） */
    val locate = object : AgentTool {
        override val id = "BrowserLocate"
        override val name = "BrowserLocate"
        override val description =
            "按可见文本模糊查找页面元素，返回 ref/tag/text 列表。当 BrowserSnapshot 给出的 ref 失效" +
                "（页面局部刷新后）且重新 snapshot 也无效时，用它按按钮/链接文字重新锚定，返回的 ref 可直接用于" +
                " BrowserClick 等工具。可先用更短的关键词重试。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "text":{"type":"string","description":"要匹配的可见文本子串（如 登录、Submit）"},
                "tag":{"type":"string","description":"限定标签名，如 button / a，默认 * 全部"},
                "limit":{"type":"integer","description":"最多返回几个，默认 10"}
            },
            "required":["text"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val text = argStr(arguments, "text")?.trim()
                ?: return "Error: 缺少 text 参数"
            if (text.isEmpty()) return "Error: text 参数不能为空"
            val tag = argStr(arguments, "tag")?.ifBlank { "*" } ?: "*"
            val limit = argInt(arguments, "limit", 10).coerceIn(1, 30)
            val found = engine.locateElements(text, tag, limit)
            if (found.isEmpty()) return "(未找到可见文本包含「$text」的元素——可尝试更短的关键词或去掉 tag 限制)"
            return found.joinToString("\n") { e ->
                "- ${e["ref"]} <${(e["tag"] ?: "*").lowercase()}> ${e["text"] ?: ""}"
            } + "\n提示：返回的 ref 可直接用于 BrowserClick / BrowserInput 等工具。"
        }
    }

    /** 标签管理（v1.6 对齐 Playwright MCP browser_tabs / BrowserUse 多标签工作流）。 */
    val tabs = object : AgentTool {
        override val id = "BrowserTabs"
        override val name = "BrowserTabs"
        override val description =
            "管理浏览器标签页：list（列出全部标签及活动标记）/ new（新建标签，可带 url 直接加载）/ switch（按 id 切换活动标签）/" +
            "close（按 id 关闭标签）。多页面工作流（登录页 + 操作页并行、比对多个结果页）必须用本工具管理上下文，" +
            "切换后 DOM ref 体系随活动页变化，操作前应重新 BrowserSnapshot。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "action":{"type":"string","enum":["list","new","switch","close"],"description":"标签操作，默认 list"},
                "url":{"type":"string","description":"action=new 时可选：新标签直接加载的网址"},
                "id":{"type":"integer","description":"action=switch/close 时必填：目标标签 id（list 输出中获取）"}
            }
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val action = argStr(arguments, "action") ?: "list"
            return withContext(kotlinx.coroutines.Dispatchers.Main) {
                // 标签表是主线程态（LinkedHashMap + WebView 操作）—— 与 chrome UI 命令同纪律
                when (action) {
                    "new" -> {
                        val url = argStr(arguments, "url")
                        val id = engine.newTab(url)
                        val tab = engine.activeTab()
                        val loaded = if (url != null) "，正在加载 $url" else "（空白页，可用 BrowserNavigate 加载）"
                        "已新建标签 id=$id$loaded。当前页面标题：${tab?.title?.takeIf { it.isNotBlank() } ?: "（加载中）"}"
                    }
                    "switch" -> {
                        val id = argInt(arguments, "id", -1)
                        if (id < 0) return@withContext "Error: 缺少 id 参数（先用 action=list 查看标签列表）"
                        if (!engine.switchTab(id)) {
                            return@withContext "Error: 标签 id=$id 不存在（用 action=list 查看有效 id）"
                        }
                        val tab = engine.activeTab()
                        "已切换到标签 id=$id：${tab?.url ?: "(空)"}\n提示：ref 随活动页变化，操作前请重新 BrowserSnapshot。"
                    }
                    "close" -> {
                        val id = argInt(arguments, "id", -1)
                        if (id < 0) return@withContext "Error: 缺少 id 参数"
                        if (!engine.closeTab(id)) {
                            return@withContext "Error: 标签 id=$id 不存在（用 action=list 查看有效 id）"
                        }
                        val rest = engine.tabsSnapshot()
                        val active = engine.activeTab()
                        if (rest.isEmpty()) "已关闭标签 id=$id。已无打开的标签，下次 BrowserNavigate 自动新建。"
                        else "已关闭标签 id=$id。剩余 ${rest.size} 个标签，当前活动：id=${active?.id ?: "-"} ${active?.url ?: ""}"
                    }
                    else -> {
                        val activeId = engine.activeTab()?.id
                        val list = engine.tabsSnapshot()
                        if (list.isEmpty()) {
                            "当前没有打开的标签（用 BrowserNavigate 打开第一个页面，或 action=new 新建）。"
                        } else {
                            list.joinToString("\n") { (id, url, title) ->
                                val mark = if (id == activeId) " ← 活动" else ""
                                "- id=$id  ${title.ifBlank { "(无标题)" }}  $url$mark"
                            } + "\n提示：switch/close 用 id 定位；切换后 ref 体系变化，先重新 BrowserSnapshot。"
                        }
                    }
                }
            }
        }
    }

    /**
     * 批量动作执行（v1.8.0）：一次调用串行执行 ≤8 个动作，把 N 次「模型往返 →
     * 工具执行」压缩为 1 次。表单填写（输入 → 选择 → 勾选 → 提交）主战场。
     */
    val batchActions = object : AgentTool {
        override val id = "BrowserBatchActions"
        override val name = "BrowserBatchActions"
        override val description =
            "按序串行执行多个浏览器动作（上限 8 个），一次调用完成整个动作序列——适用于**动作已确定**的场景：" +
                "表单填写（输标题→选分类→勾选项→点提交）、搜索（输入→回车→等结果）等，比逐个调用 click/input 快数倍。" +
                "每个动作带独立的动作后验证；**任一动作失败即停止后续**（失败摘要会标明断在第几步）。" +
                "动作类型：click / input / select / press_key / scroll / wait（条件等待，同 BrowserWaitFor 七模式）。" +
                "注意：序列依赖页面当前状态，先 BrowserSnapshot 拿 ref 再编排；不确定结果的探索性操作不要入批。"
        override val parametersSchema = """{
            "type":"object",
            "properties":{
                "actions":{
                    "type":"array",
                    "maxItems":8,
                    "description":"动作序列，按序执行",
                    "items":{
                        "type":"object",
                        "properties":{
                            "type":{"type":"string","enum":["click","input","select","press_key","scroll","wait"],"description":"动作类型"},
                            "ref":{"type":"string","description":"click/input/select 的元素稳定引用"},
                            "text":{"type":"string","description":"input 的文本（append=true 追加，press_enter=true 输入后回车）"},
                            "append":{"type":"boolean","description":"input 追加模式，默认整段替换"},
                            "press_enter":{"type":"boolean","description":"input 后回车提交"},
                            "value":{"type":"string","description":"select 的选项 value（by_text=true 按可见文本）"},
                            "by_text":{"type":"boolean","description":"select 按可见文本匹配"},
                            "key":{"type":"string","description":"press_key 的键名，如 enter / escape"},
                            "delta_y":{"type":"integer","description":"scroll 的像素，正向下负向上"},
                            "mode":{"type":"string","description":"wait 的条件类型（同 BrowserWaitFor 七模式）"},
                            "wait_value":{"type":"string","description":"wait 的条件值"},
                            "timeout_ms":{"type":"integer","description":"wait 的超时毫秒，默认 5000"}
                        },
                        "required":["type"]
                    }
                }
            },
            "required":["actions"]
        }"""
        override suspend fun execute(arguments: String): String {
            guard(engine)?.let { return it }
            val actions = parseBatchActions(arguments)
                ?: return "Error: actions 参数不合法（需为动作对象数组，每项至少含 type；可用类型 click/input/select/press_key/scroll/wait）"
            BatchActionValidator.check(actions)?.let { return it }
            val outcomes = engine.batchExecute(actions)
            val sb = StringBuilder("批量执行 ${outcomes.size}/${actions.size} 个动作：\n")
            outcomes.forEach { sb.appendLine(it.summaryLine()) }
            if (outcomes.size < actions.size) {
                sb.appendLine("⏹ 第 ${outcomes.size + 1} 个动作失败，后续 ${actions.size - outcomes.size} 个动作未执行（修正后可重新提交剩余序列）。")
            } else {
                sb.appendLine("全部完成。建议 BrowserSnapshot 获取最新页面状态。")
            }
            return sb.toString().trim()
        }
    }

    /** 解析 BrowserBatchActions 的 actions JSON 数组 → [BatchAction] 列表（非法形态返回 null）。 */
    private fun parseBatchActions(arguments: String): List<BatchAction>? = runCatching {
        val arr = json.decodeFromString<JsonObject>(arguments)["actions"]
            ?: return null
        val items = arr as? kotlinx.serialization.json.JsonArray ?: return null
        // 任一元素形态非法即整体判非法（静默丢项会造成「提交 5 个只执行 4 个」的
        // 序列错位，模型无从发现）——让模型拿到明确的参数错误重新提交。
        items.map { el ->
            val o = el as? JsonObject ?: return null
            fun s(k: String) = (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.content
            fun b(k: String) = s(k)?.toBooleanStrictOrNull() ?: false
            fun i(k: String, d: Int) = s(k)?.toIntOrNull() ?: d
            val type = when (s("type")?.lowercase()) {
                "click" -> BatchAction.Type.CLICK
                "input" -> BatchAction.Type.INPUT
                "select" -> BatchAction.Type.SELECT
                "press_key" -> BatchAction.Type.PRESS_KEY
                "scroll" -> BatchAction.Type.SCROLL
                "wait" -> BatchAction.Type.WAIT
                else -> return null
            }
            BatchAction(
                type = type,
                ref = s("ref") ?: "",
                text = s("text") ?: "",
                append = b("append"),
                pressEnter = b("press_enter"),
                value = s("value") ?: "",
                byText = b("by_text"),
                key = s("key") ?: "",
                waitMode = s("mode")?.lowercase() ?: "",
                waitValue = s("wait_value") ?: "",
                waitTimeoutMs = (s("timeout_ms")?.toLongOrNull() ?: 5_000L).coerceIn(500, 60_000),
                deltaY = i("delta_y", 0),
            )
        }
    }.getOrNull()

    fun all(): List<AgentTool> = listOf(
        navigate, snapshot, click, input, select, toggle, scroll, screenshot, show,
        fileUpload, dateInput, debugDump, contextSummary, networkLog, downloadList,
        waitFor, pageType,
        pressKey, hover, drag, extractContent, executeJs, getCookies, locate,
        tabs, batchActions
    ).map { TracedTool(it, engine, tracer) }
}
