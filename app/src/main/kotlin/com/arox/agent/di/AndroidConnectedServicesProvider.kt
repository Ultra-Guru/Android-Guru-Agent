package com.arox.agent.di

import com.arox.agent.core.engine.ConnectedServicesProvider
import com.arox.agent.core.tools.catalog.McpToolRegistrar
import com.arox.agent.core.tools.connector.ConnectorRegistry
import com.arox.agent.github.GithubTokenManager
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android 侧已连接服务聚合器（[ConnectedServicesProvider] 实现）。
 *
 * 系统提示词 "## Connected Services" 段的数据源：
 * - GitHub：Token 已配置 → 登录名 + 默认仓库 + **主动使用指令**（v3 S3
 *   升级：明确告知 agent 现在就能自主使用 github_* 工具、优先于 WebFetch、
 *   沙箱内 git clone/push 亦可用凭据 —— 用户核心诉求「确保 agent 会主动
 *   利用这个方式调用 GitHub，他要能知道自己能够使用」）；未配置 → 一行
 *   可行动指引（Coding 屏 GitHub 图标）——9 个 github_* 工具在 ToolModule
 *   无条件注册、工具目录里始终可见，沉默会让 agent 撞工具报错才知未连；
 * - 消息连接器：微信 / 飞书 / Telegram 已启用且配置凭据 → 告知
 *   ConnectorList / ConnectorSendMessage 可用。
 *
 * 设计要点：
 * - 只读快照，无 IO（TokenManager / ConnectorRegistry 均为内存 + 本地
 *   存储）；引擎每轮 buildSystemPrompt 调用一次，开销可忽略。
 * - 除 GitHub 外未连接服务仍**不注入**（与 Live Environment 的 fail-open
 *   一致：不知道的不说，避免教模型一个错误事实）—— GitHub 是唯一例外：
 *   其工具恒注册在场（见上），未连接一行指引比沉默更诚实。未连接时模型
 *   调用 github_* 会拿到可行动的引导文案（见 GithubTools 的错误处理），
 *   两处文案指向同一入口。
 */
@Singleton
class AndroidConnectedServicesProvider @Inject constructor(
    private val githubTokenManager: GithubTokenManager,
    private val connectorRegistry: ConnectorRegistry,
    // P0 修复（连接即可见）：MCP 一等工具注册表快照源
    private val mcpToolRegistrar: McpToolRegistrar,
    // 手机操控总开关（实时读设置）：开启时 Phone* 工具并入请求 + 注入操作指南
    private val settingsRepository: com.arox.agent.ui.screen.settings.SettingsRepository? = null
) : ConnectedServicesProvider {

    override fun connectedServicesSummary(): String? {
        val sections = mutableListOf<String>()

        // ═══ GitHub ═══
        if (githubTokenManager.isConnected()) {
            val login = githubTokenManager.getUsername() ?: "(unknown)"
            // 默认仓库未设置时同样可行动：问用户或用 GithubSearchRepos 自找
            val repo = githubTokenManager.defaultRepo.value.ifBlank {
                "not set — ask the user or use GithubSearchRepos"
            }
            sections.add(
                "GitHub: CONNECTED as $login.\n" +
                    "  Default workspace repo: $repo.\n" +
                    "  You CAN and SHOULD use GitHub autonomously right now: verify with\n" +
                    "  GithubGetUser, read/write files with GithubReadFile / GithubWriteFile,\n" +
                    "  manage issues with GithubCreateIssue / GithubListIssues, search code\n" +
                    "  with GithubSearchCode. Prefer github_* tools over generic WebFetch\n" +
                    "  for ANY github.com task. git clone/push inside the Ubuntu sandbox also\n" +
                    "  works with your credentials (TerminalExec / git tools inject them)."
            )
        } else {
            // v3 S3：未连接也注入一行可行动指引（github_* 工具恒注册在场，
            // 沉默只会让 agent 撞工具报错；见类 KDoc 的例外说明）
            sections.add(
                "GitHub: NOT connected — ask the user to tap the GitHub icon on the " +
                    "Coding toolbar to add a PAT (Settings → GitHub also works)."
            )
        }

        // ═══ 消息 / 服务连接器（微信 / 飞书 / Telegram / 自定义）═══
        val enabled = connectorRegistry.getEnabled()
        if (enabled.isNotEmpty()) {
            val ready = enabled.filter { !it.apiKey.isNullOrBlank() || it.endpoint.isNotBlank() }
            if (ready.isNotEmpty()) {
                val lines = ready.joinToString("\n") { def ->
                    val credState = if (def.apiKey.isNullOrBlank()) "endpoint-only" else "configured"
                    "  - ${def.id} (${def.name}) [$credState]"
                }
                sections.add(
                    "Messaging/service connectors (ENABLED):\n$lines\n" +
                        "  Call ConnectorList to see live status; send messages with\n" +
                        "  ConnectorSendMessage (WeChat Work bot / Feishu bot / Telegram bot)."
                )
            }
        }

        // ═══ 手机操控（Phone* 工具族）：开关开启才注入操作指南 ═══
        if (phoneControlEnabled()) {
            sections.add(com.arox.agent.core.tools.builtin.phone.PhoneToolIds.OPERATING_GUIDE)
        }

        if (sections.isEmpty()) return null
        return sections.joinToString("\n\n")
    }

    private fun phoneControlEnabled(): Boolean =
        settingsRepository?.agentSettings?.value?.phoneControlEnabled == true

    override fun connectedToolIds(): Set<String> {
        val ids = mutableSetOf<String>()
        // ═══ GitHub：Token 已配置 → 9 个 github_* 原生工具全部进请求 ═══
        //（提示词宣称 "github_* tools are ready" —— tools 数组必须真的有它们）
        if (githubTokenManager.isConnected()) {
            ids += GITHUB_TOOL_IDS
        }
        // ═══ 已连接 MCP 服务器的一等工具（上限 MAX_MCP_TOOLS；公平份额快照）═══
        // 2026-11 可见性修复：旧实现按 registeredSnapshot() 的 CHM 迭代序先到
        // 先得 —— 内置预置台（github/fs/memory/thinking/search）自带 17+ 工具，
        // 用户自装服务器在 12 个名额里几乎永远排不上（「装了 MCP 但 agent 不用」
        // 的根因之一）。改为 [McpToolRegistrar.prioritizedToolIds]：用户自装优先
        // + 服务器间轮转交错；上限 12 → 24（ToolRequestBudget 扩展预算 48 条/
        // 48KB 共享，MCP 常驻 schema ~1KB，与 ToolActivationStore.maxActive(24)
        // 拉平后仍有余量；超出部分按目录/ToolSearch 渐进披露）。
        var mcpBudget = MAX_MCP_TOOLS
        for (toolId in mcpToolRegistrar.prioritizedToolIds()) {
            if (mcpBudget <= 0) break
            if (ids.add(toolId)) mcpBudget--
        }
        // ═══ 手机操控：总开关开启 → 11 个 Phone 工具全部进请求 ═══
        if (phoneControlEnabled()) {
            ids += com.arox.agent.core.tools.builtin.phone.PhoneToolIds.ALL
        }
        return ids
    }

    companion object {
        /** GithubTools.kt 注册的 9 个原生工具 id（连接即全部可见）。 */
        private val GITHUB_TOOL_IDS: Set<String> = setOf(
            "GithubGetUser", "GithubListRepos", "GithubReadFile",
            "GithubWriteFile", "GithubCreateIssue", "GithubListIssues",
            "GithubSearchCode", "GithubListBranches", "GithubSearchRepos"
        )

        /**
         * MCP 一等工具并入请求的数量上限 —— CORE 集在 ToolRequestBudget 两级
         * 预算下无条件进入请求（不再挤占扩展额度），此上限只约束「已连接服务」
         * 这一扩展层自身的规模（与会话激活共享 MAX_EXTENSION_TOOLS / 48KB 预算）。
         * 24 = 与 ToolActivationStore.maxActive(24) 拉平；超额部分由 Tool Catalog
         * 列名渐进披露（EnginePrompts 的未预载服务器清单），不再无声丢失。
         */
        private const val MAX_MCP_TOOLS = 24
    }
}
