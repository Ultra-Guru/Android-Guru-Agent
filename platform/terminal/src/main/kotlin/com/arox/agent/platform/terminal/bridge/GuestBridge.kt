package com.arox.agent.platform.TerminalBridge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * T82 — apexctl Guest↔Host Bridge（Termux `termux-api` 的架构等价物，基线 §11.1）。
 *
 * ## Termux 的做法
 * Termux:API 是一个独立 app + `termux-battery-status` 等 CLI；CLI 与 API app 经
 * Android IPC 通信。我们没有第二个 app —— 用 **文件队列协议** 在同一个进程内
 * 打通两侧：
 *
 * ```
 * guest 脚本                          host（Android app 进程）
 * ───────────                         ─────────────────────
 * apexctl clipboard get   ──写──▶  <home>/.apex/bridge/req/<id>.json
 * （轮询 resp/<id>.json）  ◀──写── GuestBridgeService 轮询 req/ → handler → resp/
 * ```
 *
 * 关键设计：桥目录放在**持久化 home bind**（host `<filesDir>/linux/home/.apex/bridge`
 * = guest `/root/.apex/bridge`）—— 复用现有 bind，不引入第 4 个 bind 面。host 与
 * guest（PRoot，同 uid）对同一目录读写，无权限问题。
 *
 * ## 协议
 * 请求：`{"id":"<id>","action":"<name>","args":<json>}`
 * 响应：`{"id":"<id>","ok":true,"data":<string>}` 或
 * `{"id":"<id>","ok":false,"error":"<msg>","hint":<string>}`
 * （hint 仅在 #854 门禁拒绝时出现，引导用户去设置开启或改用安全通道）
 *
 * ## Handler（app 层注册，Android 能力宿主）
 * 生产 DI 注册：clipboard（get/set，ClipboardManager，#854 起默认关 ——
 * [BridgeAccessRefused] 门禁拒绝）、device-info、battery。
 * guest 侧 `apexctl <action> [argsJson]` 与 agent 侧 `TerminalBridge call`
 * 走**同一组 handler**（行为对称可测试；同一道门禁同步覆盖）。
 *
 * ## 诚实降级
 * - 服务未启动 → 脚本轮询 10s 超时 → `BRIDGE_TIMEOUT`（退出码 1）；
 * - 未知 action → `BRIDGE_UNKNOWN_ACTION`；
 * - handler 失败 → `ok:false` + error；
 * - handler 门禁拒绝（#854，如剪贴板桥默认关） → `ok:false` + error + hint。
 */
interface GuestBridgeHandler {
    /** 动作名（apexctl 第一个参数）。 */
    val action: String

    /** 一行描述（TerminalBridge status 输出用）。 */
    val description: String

    /**
     * @param argsJson 调用方传入的 JSON 参数（可能为 "null"/任意 JSON 文本；handler 自行解析）。
     * @return data 字符串（原样进响应 data）或抛异常（→ ok:false）。
     */
    suspend fun handle(argsJson: String): String
}

/**
 * #854 桥门禁拒绝（fail-closed）：handler 抛出本异常 → [GuestBridgeService.dispatch]
 * 折叠为 `ok:false` + error（稳定错误码）+ hint（引导文案）的结构化拒绝。
 *
 * 用途：剪贴板桥默认关闭 —— 模型 / guest 脚本拿到的不是静默空数据，
 * 而是可读、可引导（去设置开启 / 改用金库）的诚实拒绝。
 */
class BridgeAccessRefused(
    /** 稳定错误码（模型可据此分支；如 CLIPBOARD_ACCESS_DISABLED）。 */
    val code: String,
    /** 一行引导文案（去哪里开启 / 改用哪条安全通道）。 */
    val hint: String
) : RuntimeException(code)

/** 一次桥调用的响应。 */
data class BridgeResponse(
    val id: String,
    val ok: Boolean,
    val data: String? = null,
    val error: String? = null,
    /** #854 门禁拒绝时的一行引导（仅 error 路径出现；data 路径恒 null）。 */
    val hint: String? = null
) {
    fun toJson(): String {
        val d = data?.let { ",\"data\":" + jsonString(it) } ?: ""
        val e = error?.let { ",\"error\":" + jsonString(it) } ?: ""
        val h = hint?.let { ",\"hint\":" + jsonString(it) } ?: ""
        return """{"id":${jsonString(id)},"ok":$ok$d$e$h}"""
    }

    private fun jsonString(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append("\\u%04x".format(c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }
}

/**
 * Host 侧桥服务：轮询请求目录 → 分发 → 写响应。同时提供 agent 直连入口
 * [dispatch]（同一 handler 集，无文件往返）。
 */
class GuestBridgeService(
    /** host 侧桥根目录（= 持久化 home 下的 .apex/bridge；调用方保证 home 已 ensureReady）。 */
    private val bridgeRoot: File,
    private val handlers: List<GuestBridgeHandler>,
    private val scope: CoroutineScope,
    private val pollIntervalMs: Long = 500L
) {
    private val handlersByAction = handlers.associateBy { it.action }
    private var pollJob: Job? = null

    val requestDir: File get() = File(bridgeRoot, "req")
    val responseDir: File get() = File(bridgeRoot, "resp")

    /** 已注册动作（诊断/工具输出）。 */
    fun supportedActions(): Map<String, String> = handlersByAction.mapValues { it.value.description }

    /** 确保目录 + apexctl 脚本就位（幂等）。返回动作报告。 */
    fun ensureInstalled(): List<String> {
        val actions = mutableListOf<String>()
        if (!requestDir.isDirectory && requestDir.mkdirs()) actions.add("created ${requestDir.relativeToOrSelf(bridgeRoot.parentFile)}")
        if (!responseDir.isDirectory && responseDir.mkdirs()) actions.add("created resp/")
        val script = File(bridgeRoot.parentFile, "bin/$SCRIPT_NAME")
        if (!script.isFile || script.readText() != ApexBridgeScript.SCRIPT) {
            script.parentFile.mkdirs()
            script.writeText(ApexBridgeScript.SCRIPT)
            script.setExecutable(true, false)
            actions.add("installed $SCRIPT_NAME (guest: /root/.apex/bin/$SCRIPT_NAME)")
        }
        actions += ensureShellHintInstalled()
        return actions
    }

    /**
     * S07（PTY 断点 GuidedBridge 决策）：guest 交互会话内 Android 命令
     * （pm/am/dumpsys/…）必然 `not found`（PTY 走 libproot → bash -i，无
     * TerminalExec 的自动回落）。在持久化 home 的 .bashrc 里幂等安装一个
     * **托管块**（标记对包裹，已存在不重复写）：command_not_found_handle 对
     * Android 专有命令给出「改用 apexctl device」引导（返回 127 语义不变）。
     *
     * 回滚 = 删除该托管块（或整个 .apex 目录，幂等安装会重建）。
     */
    private fun ensureShellHintInstalled(): List<String> {
        val bashrc = File(bridgeRoot.parentFile.parentFile, ".bashrc")
        return runCatching {
            if (bashrc.isFile && bashrc.readText().contains(HINT_MARKER_BEGIN)) {
                return emptyList()
            }
            bashrc.appendText("\n$HINT_MARKER_BEGIN\n${ApexBridgeScript.SHELL_HINT}\n$HINT_MARKER_END\n")
            listOf("installed .bashrc android-command hint (guest: /root/.bashrc)")
        }.getOrDefault(emptyList())
    }

    /** 启动轮询（幂等）。 */
    fun start(): Boolean {
        ensureInstalled()
        if (pollJob?.isActive == true) return false
        pollJob = scope.launch {
            while (isActive) {
                runCatching { pollOnce() }
                delay(pollIntervalMs)
            }
        }
        return true
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    val isRunning: Boolean get() = pollJob?.isActive == true

    /** 单轮：处理 req/ 下全部请求文件。 */
    internal suspend fun pollOnce(): Int {
        val files = requestDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return 0
        var handled = 0
        for (f in files) {
            val raw = runCatching { f.readText() }.getOrNull()
            if (raw == null) {
                runCatching { f.delete() }
                continue
            }
            val parsed = parseRequest(raw)
            val response = if (parsed == null) {
                BridgeResponse(id = "unknown", ok = false, error = "BRIDGE_MALFORMED_REQUEST")
            } else {
                dispatch(parsed.second, parsed.third)
            }
            val respFile = File(responseDir, "${parsed?.first ?: "unknown"}.json")
            runCatching { respFile.writeText(response.toJson()) }
            runCatching { f.delete() }
            handled++
        }
        return handled
    }

    /**
     * 分发一次调用（agent 直连与 guest 文件队列共用语义）。
     * @return 响应（id 由调用方填充或 unknown）。
     */
    suspend fun dispatch(action: String, argsJson: String): BridgeResponse {
        val handler = handlersByAction[action]
            ?: return BridgeResponse(id = "unknown", ok = false, error = "BRIDGE_UNKNOWN_ACTION")
        return try {
            BridgeResponse(id = "unknown", ok = true, data = handler.handle(argsJson))
        } catch (e: BridgeAccessRefused) {
            // #854：门禁拒绝是结构化契约（稳定错误码 + 引导文案），
            // 不是普通失败 —— 单列分支，绝不落成裸异常 message。
            BridgeResponse(id = "unknown", ok = false, error = e.code, hint = e.hint)
        } catch (e: Exception) {
            BridgeResponse(id = "unknown", ok = false, error = e.message ?: e.javaClass.simpleName)
        }
    }

    /** 解析 {"id":..,"action":..,"args":..}（宽松：无 id/args 也可）。 */
    internal fun parseRequest(raw: String): Triple<String, String, String>? {
        val id = Regex(""""id"\s*:\s*"([^"]*)"""").find(raw)?.groupValues?.getOrNull(1) ?: return null
        val action = Regex(""""action"\s*:\s*"([^"]*)"""").find(raw)?.groupValues?.getOrNull(1) ?: return null
        // 125 = closing-brace codepoint（CI 原始字符计数门禁 —— 字面量会破坏平衡）
        val args = Regex(""""args"\s*:\s*(.*)""").find(raw)?.groupValues?.getOrNull(1)
            ?.trim()?.trimEnd(125.toChar())?.trim()?.removeSurrounding("\"")
        return Triple(id, action, args?.takeIf { it.isNotEmpty() } ?: "null")
    }

    companion object {
        const val SCRIPT_NAME = "apexctl"

        /** .bashrc 托管块标记（幂等安装 / 回滚定位用）。 */
        internal const val HINT_MARKER_BEGIN = "# >>> apex device-bridge (managed) >>>"
        internal const val HINT_MARKER_END = "# <<< apex device-bridge (managed) <<<"
    }
}

/**
 * guest 侧 `apexctl` 脚本（POSIX sh —— Ubuntu base 的 dash/bash 均可执行）。
 * 写到 host `<home>/.apex/bin/apexctl`，经 home bind 在 guest 内为
 * `/root/.apex/bin/apexctl`。
 *
 * S09 起新增 `device` action：`apexctl device '<DeviceOps JSON>'` —— 与
 * Agent 侧 DeviceOps 工具走**同一个** DeviceOpsPort（同一 preflight /
 * gate / 审计；不可逆意图在 guest 里同样必须 dry_run → confirm_token → 执行）。
 */
object ApexBridgeScript {
    val SCRIPT = """
        #!/bin/sh
        # apexctl — Android capability bridge (Android-Guru-Agent T82)
        # Usage: apexctl <action> [argsJson]
        #   e.g. apexctl clipboard get
        #        apexctl clipboard set '"hello from ubuntu"'
        #        apexctl device '{"intent":"package.list"}'
        #        apexctl device '{"intent":"package.uninstall_for_user","params":{"package":"x"},"dry_run":true}'
        REQ=${'$'}HOME/.apex/bridge/req
        RESP=${'$'}HOME/.apex/bridge/resp
        action="${'$'}1"; args="${'$'}2"; [ -n "${'$'}args" ] || args=null
        id="$$-$(date +%s%N 2>/dev/null || date +%s)"
        mkdir -p "${'$'}REQ" "${'$'}RESP" 2>/dev/null
        printf '{"id":"%s","action":"%s","args":%s}' "${'$'}id" "${'$'}action" "${'$'}args" > "${'$'}REQ/${'$'}id.json" 2>/dev/null || {
          echo '{"ok":false,"error":"BRIDGE_REQ_DIR_UNAVAILABLE"}' >&2; exit 1; }
        i=0
        while [ ${'$'}i -lt 100 ]; do
          if [ -f "${'$'}RESP/${'$'}id.json" ]; then
            cat "${'$'}RESP/${'$'}id.json"; rm -f "${'$'}RESP/${'$'}id.json"; exit 0
          fi
          sleep 0.1 2>/dev/null || sleep 1
          i=$((i+1))
        done
        echo '{"ok":false,"error":"BRIDGE_TIMEOUT"}' >&2
        exit 1
    """.trimIndent()

    /**
     * .bashrc 托管块内容（S07 PTY 断点引导）：Android 专有命令 not found 时
     * 给出 apexctl device 引导；其余命令保持 bash 原生 127 语义。
     */
    val SHELL_HINT = """
        command_not_found_handle() {
          case "${'$'}1" in
            pm|am|dumpsys|cmd|settings|getprop|setprop|appops|input|wm|screencap|screenrecord|logcat|service|content|sm|atrace)
              echo "apex: '${'$'}1' is an Android host command and does not exist in this Ubuntu session." >&2
              echo "apex: use the DeviceOps tool, or run: apexctl device '{\"intent\":\"probe.id\"}' (DeviceOps JSON)" >&2
              return 127
              ;;
          esac
          echo "bash: ${'$'}1: command not found" >&2
          return 127
        }
    """.trimIndent()
}
