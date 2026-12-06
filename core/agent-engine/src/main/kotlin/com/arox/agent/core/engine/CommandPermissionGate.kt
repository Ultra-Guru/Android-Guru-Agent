package com.arox.agent.core.engine

import java.util.concurrent.ConcurrentHashMap

/**
 * 简单高风险命令确认门。
 *
 * 规则：
 * - 普通命令直接执行
 * - 高风险命令弹窗询问
 * - 用户可选择：
 *   1. 允许一次
 *   2. 本会话允许该命令
 *   3. 拒绝
 */
class CommandPermissionGate(
    private val gateway: UserQuestionGateway,
    /**
     * 统一同意账本（Spec 2.2 §4.4 规则 2）：本门的用户答复（允许一次 / 本会话允许 / 拒绝）
     * 与 DCP 的 confirm_token 决策落同一本账；null = 未注入（既有调用方零改动，行为不变）。
     * 账本只作记录与查询面 —— 放行判定仍走本门自身的会话集，不读账本（防口径耦合）。
     */
    private val ledger: UnifiedConsentLedger? = null,
) {

    // P2-8 修复：ensureAllowed 是 suspend，可能从多个工具执行协程并发进入；
    // mutableSetOf 非线程安全，并发 add 会丢条目甚至损坏内部结构。
    private val sessionAllowedCommands: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // P2-8 修复：旧实现匹配前只 trim——高危模式全部要求空格（"rm "、"dd "），
    // `rm\t-rf /`、`rm\n-rf /` 等用 TAB/换行分隔的命令绕过门禁。
    // 匹配前统一归一化：trim + 把任意空白折叠为单个空格。
    private val whitespaceRun = Regex("\\s+")

    private fun normalize(command: String): String =
        command.trim().replace(whitespaceRun, " ")

    // P-修复：`VAR=1 rm -rf /`、`"r"m -rf /`、`env rm ...` 等前缀混淆绕过。
    // 匹配基准 = 全文子串（捕获嵌入的 pm uninstall / > /dev/ 等）∪
    // 剥离赋值前缀与引号混淆后的首命令链。
    private val envAssignmentPrefix = Regex("^[A-Za-z_][A-Za-z0-9_]*=(\\S*\\s+)*")
    private val quoteChars = charArrayOf('"', '\'', '\\')

    /** 剥离 `VAR=v` 前缀与 token 内引号/转义混淆（如 `"r"m` → `rm`）后的归一化命令。 */
    private fun stripObfuscation(command: String): String {
        var stripped = command
        // 连续剥离多个赋值前缀（VAR=1 FOO=bar rm ...）
        while (true) {
            val next = envAssignmentPrefix.replaceFirst(stripped, "")
            if (next == stripped) break
            stripped = next
        }
        // 移除引号/转义字符（"r"m → rm；不影响子串级高危模式匹配）
        return stripped.filter { it !in quoteChars }
    }

    // 真机 P0 修复：高危模式改为**词边界**匹配（旧实现对整条命令做 `contains`，
    // `git add .`命中 "dd "、`platform `/`confirm `/`transform ` 命中 "rm "、
    // `--format`/`npm run format` 命中 "format" —— 编码 agent 最高频的 git 工作流
    // 每步弹「危险命令」，后台时更按 5 分钟超时拒绝；仓库自己的测试注释曾承认
    // 「git add 本就会确认」）。两类模式：
    // - 命令词（rm / dd / su / mount …）：前一字符不能是字母/数字/下划线/连字符
    //   （`git add`≠dd、`--format`≠format、`clang-format`≠format），后一字符不能
    //   是字母数字下划线（`sudo`≠su、`mountpoint`≠mount）；`/bin/rm`、`busybox rm`、
    //   `VAR=1 rm`（剥离前缀后）仍命中。
    // - 短语（pm uninstall / reset --hard …）：首词要求词边界，按归一化空白匹配；
    //   flag 型短语允许后接其它 flag 字母（`clean -fd` / `clean -fdx`）。
    // - 重定向类（> /dev/ 等）保持纯子串。
    // "format" 已移除：Linux/Android 无此破坏性二进制（mkfs 已单列），它只制造
    // `npm run format` / `--format` 误报。
    private val wordBefore = "(?<![A-Za-z0-9_-])"
    private val wordAfter = "(?![A-Za-z0-9_])"

    private fun commandWords(vararg names: String): List<Regex> =
        names.map { Regex(wordBefore + Regex.escape(it) + wordAfter) }

    private fun phrase(pattern: String, after: String = "(?=\\s|$)"): Regex =
        Regex(wordBefore + Regex.escape(pattern) + after)

    private val highRiskPatterns: List<Regex> = buildList {
        addAll(
            commandWords(
                "rm", "rmdir", "reboot", "shutdown", "poweroff", "dd", "mkfs",
                "chown", "mount", "umount", "fusermount", "killall", "pkill", "su"
            )
        )
        add(phrase("pm uninstall", wordAfter))
        add(phrase("pm clear", wordAfter))
        add(phrase("pm disable", wordAfter))
        add(phrase("pm enable", wordAfter))
        add(phrase("am force-stop", wordAfter))
        add(phrase("settings put", wordAfter))
        add(phrase("settings delete", wordAfter))
        add(Regex(wordBefore + "chmod 0?777(?![0-7])"))
        // 重定向到设备 / 系统目录（纯子串，见上）
        addAll(
            listOf(
                "> /dev/", "> /etc/", ">> /etc/", "> /system", ">> /system",
                "> /proc", "> /sys/", ">> /sys/"
            ).map { Regex(Regex.escape(it)) }
        )
        // Git 审计 P0-6（纵深防御）：git 破坏性/配置逃逸命令此前零覆盖，
        // TerminalExec 里的 `git push --force` 等全部直通。这里按词边界短语匹配
        // 补齐经典破坏性形态——CodeGitRun 通道的精确分类在 GitCommandPolicy
        // （解析后 argv），本表是自由命令通道的兜底（粗粒度，宁误伤不漏放）。
        // 注意:isHighRisk 对命令 lowercase 后匹配——模式必须全小写
        // ("branch -D" 永不命中大写原文被小写化后的文本);副作用:小写化后
        // "git -C <dir>" 与 "git -c <k=v>" 无法区分,一并保守确认
        add(phrase("reset --hard", wordAfter))
        add(phrase("push --force", wordAfter))
        add(phrase("push -f"))
        add(phrase("clean -f", "(?=\\s|[a-z-]|$)"))
        add(phrase("branch -d"))
        add(phrase("filter-branch", wordAfter))
        add(phrase("reflog expire", wordAfter))
        add(phrase("update-ref -d"))
        add(phrase("git -c"))
        add(phrase("git config"))
    }

    /**
     * 高危命令确认。
     *
     * @param command 原始命令（内部归一化后匹配）
     * @param executionContext 执行环境描述（v3：如「Ubuntu 沙箱（proot-ubuntu）· 目录
     *  /workspace」）—— 弹窗展示「将在哪、什么目录执行」，而不是裸命令字符串；
     *  双模式下同一条 rm 在 Ubuntu 沙箱与 Android 宿主上后果完全不同，授权
     *  决策必须看到这个上下文。null = 调用方无此信息，弹窗退化为旧行为。
     */
    suspend fun ensureAllowed(command: String, executionContext: String? = null): Boolean {
        val normalized = normalize(command)

        if (!isHighRisk(normalized)) {
            return true
        }

        if (isSessionAllowed(normalized)) {
            return true
        }

        val question = AgentQuestion(
            // #365：定性档位（危险）而非「高风险」数字化等级措辞
            title = "危险命令需要确认",
            // v3：执行环境上下文拼入描述（命令在前，环境在后 —— 授权决策的
            // 第一信息仍是命令本身）。
            description = if (executionContext.isNullOrBlank()) normalized
                          else "$normalized\n\n将在：$executionContext",
            options = listOf(
                AgentQuestionOption(
                    id = "allow_once",
                    label = "允许一次",
                    description = "仅本次允许执行该命令"
                ),
                AgentQuestionOption(
                    id = "allow_session",
                    label = "本会话允许",
                    description = "本次会话中相同命令不再询问"
                ),
                AgentQuestionOption(
                    id = "deny",
                    label = "拒绝",
                    description = "不执行该命令，让 Agent 改用其他方案",
                    recommended = true
                )
            ),
            allowCustom = false,
            allowSkip = false
        )

        val answer = gateway.ask(question)

        return when (answer.selectedOptionId) {
            "allow_once" -> {
                ledger?.record(
                    UnifiedConsentLedger.Issuer.COMMAND_GATE, normalized,
                    UnifiedConsentLedger.Decision.ALLOW_ONCE,
                )
                true
            }
            "allow_session" -> {
                sessionAllowedCommands.add(normalized)
                ledger?.record(
                    UnifiedConsentLedger.Issuer.COMMAND_GATE, normalized,
                    UnifiedConsentLedger.Decision.ALLOW_SESSION,
                )
                true
            }
            else -> {
                ledger?.record(
                    UnifiedConsentLedger.Issuer.COMMAND_GATE, normalized,
                    UnifiedConsentLedger.Decision.DENY,
                )
                false
            }
        }
    }

    private fun isHighRisk(command: String): Boolean {
        val lower = command.lowercase()
        // 双基准：① 原文（捕获嵌入链 pm uninstall / > /dev/ 等）
        //          ② 剥离 VAR= 前缀 + 引号混淆后的文本（防 "r"m / VAR=1 rm 前缀逃逸）
        val deobfuscated = stripObfuscation(lower)
        return highRiskPatterns.any { pattern ->
            pattern.containsMatchIn(lower) || pattern.containsMatchIn(deobfuscated)
        }
    }

    private fun isSessionAllowed(command: String): Boolean {
        return sessionAllowedCommands.contains(command)
    }
}
