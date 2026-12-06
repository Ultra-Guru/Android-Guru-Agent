package com.arox.agent.tools

import com.arox.agent.core.logging.AppLogger
import com.arox.agent.core.logging.LogCategory
import com.arox.agent.github.GithubTerminalEnvInjector
import com.arox.agent.platform.TerminalExec.CommandSpawner
import com.arox.agent.platform.TerminalExec.SpawnRequest
import com.arox.agent.platform.TerminalExec.SpawnedCommand
import com.arox.agent.platform.terminal.linux.CpuArchitecture
import com.arox.agent.platform.terminal.linux.LinuxDistribution
import com.arox.agent.platform.terminal.linux.RootfsDescriptor
import com.arox.agent.platform.terminal.environment.LinuxEnvironmentManager
import com.arox.agent.platform.terminal.proot.HostRootBridge
import com.arox.agent.platform.terminal.proot.PRootArgvCapabilities
import com.arox.agent.platform.terminal.proot.PRootBind
import com.arox.agent.platform.terminal.proot.PRootCommand
import com.arox.agent.platform.terminal.proot.PRootCommandBuilderImpl
import com.arox.agent.platform.terminal.proot.PRootEnvTrampoline
import com.arox.agent.platform.terminal.proot.PRootHostEnvironment
import com.arox.agent.platform.terminal.proot.PRootLaunchRequest
import com.arox.agent.platform.terminal.proot.PRootLibtallocStaging
import com.arox.agent.platform.terminal.proot.SharedStorageBridge
import com.arox.agent.platform.terminal.proot.SystemBindProfile
import com.arox.agent.platform.terminal.workspace.AbsolutePath
import com.arox.agent.platform.terminal.workspace.GuestUserHome
import com.arox.agent.platform.terminal.workspace.WorkspacePath
import java.io.File

/** 应用日志标签。 */
private const val TAG = "ProotExec"

/**
 * # ProotCommandSpawner —— `TerminalExec` 的 Ubuntu 沙箱通道（P0 架构断层修复）
 *
 * ## 问题（用户反馈"Ubuntu 根本用不了、Shell 也用不了"的根因）
 * 旧链路里 `TerminalExec` 的 [PrivilegedCommandSpawner] 只有三条 **Android 宿主**
 * 通道（su / Shizuku / /system/bin/sh），永不进入 PRoot Ubuntu。Agent 在
 * Ubuntu 会话里按系统提示词直觉执行 `python3 / gcc / apt / git / npm` 时全部
 * `not found`；唯一能进 Ubuntu 的 PTY 会话四步舞（create→run→wait→observe）
 * 对一次性命令又重又慢 —— 模型一旦走 TerminalExec 就必然失败。
 *
 * ## 本通道的路由策略（诚实、可预期）
 * 1. **rootfs 未就绪** → 原样回落 [fallback]（su > Shizuku > local-sh），行为与
 *    旧版完全一致，`channel` 字段如实标注；
 * 2. **命令是 Android 专有二进制**（am/pm/dumpsys/settings/…，见
 *    [ANDROID_ONLY_COMMANDS]）→ 回落 [fallback] —— 设备控制类命令在 Ubuntu 里
 *    没有意义，路由过去只会得到 "not found"；
 * 3. **其余命令 + rootfs 就绪** → PRoot Ubuntu 通道（`channel="proot-ubuntu"`），
 *    argv 由 [PRootCommandBuilderImpl] 组装（与 PTY 会话 / git runner 同一单源，
 *    自带 TM6 注入守卫）。
 *
 * ## cwd 语义（host → guest 映射，绝不静默改变命令含义）
 * | SpawnRequest.cwd | guest cwd | 说明 |
 * |---|---|---|
 * | null | /workspace | 与 PTY 会话默认一致（文件工具写入的目录） |
 * | /（host 根） | /host | 真实系统根 bind（[HostRootBridge]；「整个系统」工作区） |
 * | /storage/emulated/0/… | /sdcard/… | 共享存储 bind（Termux 语义） |
 * | <filesDir>/linux/home/… | /root/… | 持久化 home bind（与终端会话互通） |
 * | <filesDir>/linux/workspaces/… | /workspace | 该工作区 bind 到 /workspace（与 git runner 一致） |
 * | 其它**真实存在**的 host 目录 | 原路径 | 追加 `同路径:同路径` bind —— 绝对路径引用不失效 |
 * | 不存在的目录 | — | 抛 FileNotFoundException（与 ProcessBuilder.directory 语义一致，引擎转 spawn failure） |
 *
 * workspace 恒定 bind 为 guest /workspace（[PRootCommandBuilderImpl] 内置），
 * host 侧取 filesDir/linux/workspaces/default（不存在则诚实跳过 —— 构建器
 * 要求 workspacePath 必须可 bind，此时退用 rootfs 内部 /workspace 目录）。
 *
 * ## env 三层分离（G4 纪律，与 PRootHostEnvironment 不变量一致）
 * - proot 宿主 env（PROOT_TMP_DIR / PROOT_LOADER / PROOT_NO_SECCOMP /
 *   LD_LIBRARY_PATH / PATH）经 ProcessBuilder 整体替换传入；
 * - guest env 只经 env trampoline 传入：PATH（LinuxEnvironmentManager.GUEST_PATH
 *   单源）、TERM=dumb（管道执行无终端转义）、HOME=/root、LANG=C.UTF-8、
 *   PWD/TMPDIR 对齐 -w；SpawnRequest.env 追加在其后（调用方显式 env 优先）；
 *   v3 S3（G2）+ Git 审计 P0-1：命令首词为 git/gh 且 GitHub 已连接时，
 *   [GithubTerminalEnvInjector] 最后追加 GIT_ASKPASS（一次性凭据脚本
 *   路径，[com.arox.agent.github.GithubCredentialIssuer] 签发）+
 *   GIT_TERMINAL_PROMPT=0——**PAT 零进 env**（旧实现把 GH_TOKEN 注入
 *   整个 sh -c 进程，复合命令后半段与恶意 hooks 可直接读走）；
 * - Android app 进程的任何变量不被继承。
 *   env 值含 `\n` / NUL 的条目（TM6 守卫会拒绝）在进入构建器前被过滤并在
 *   stderr 提示（诚实而非崩溃）。
 *
 * ## 与 ExecEngine 的契约
 * [spawn] 是同步调用：rootfs 就绪检查是单次 `File.exists()`（毫秒级）；
 * proot 前置（libtalloc symlink / PROOT_TMP_DIR）为幂等轻量文件操作。
 * stdout/stderr 分离、真实 waitpid、超时强杀全部由 ExecEngine 既有管线
 * 处理；`--kill-on-exit` 保证 destroyForcibly(proot) 后 guest 孙进程不残留。
 */
class ProotCommandSpawner(
    /** PRoot 宿主环境（hostEnv / prootBinary / staging 单源）。 */
    private val hostEnvironment: PRootHostEnvironment,
    /** rootfs 安装基目录（RootfsInstallLayout baseDir：current 标记 + versions/）。 */
    private val rootfsDir: File,
    /** rootfs 就绪门禁（false = 通道不可用，回落 fallback）。 */
    private val isRootfsReady: () -> Boolean,
    /** 默认工作区 host 目录（filesDir/linux/workspaces/default；null = 无）。 */
    private val defaultWorkspaceDir: File?,
    /** 持久化 home 宿主目录（filesDir/linux/home；null = 跳过 home bind）。 */
    private val persistentHomeDir: File?,
    /** 回落通道（Android 宿主三通道）。 */
    private val fallback: CommandSpawner = PrivilegedCommandSpawner(),
    /**
     * T92（D5 完成度）：argv 能力源（PRootCapabilitySource —— 非挂起读取，
     * 预取未完成 = 保守省略基线）。spawn 非挂起契约不动，argv 按探针实测
     * 能力自适应（与终端会话/apt 同款能力门，根除默认 Termux 基线的静默
     * 差异）。默认 Termux 基线仅保既有测试夹具语义；生产 DI 注入真实源。
     */
    private val capabilities: () -> PRootArgvCapabilities = { PRootArgvCapabilities.TERMUX_BUNDLED },
    /**
     * v3 S3（G2）：GitHub PAT 供应器（null = 不注入，既有测试夹具零变化）。
     * 命令首词为 git/gh 且已连接时注入凭据（agent 经 TerminalExec 跑
     * git clone / gh repo list 等真实可用）。
     */
    private val gitHubTokenProvider: (() -> String?)? = null,
    /**
     * S07：Android 专有可执行名集合的 **manifest 派生源**（DCP intents.json
     * 的 argv[0] 集合）。null = 仅用下方历史手写集合（零回归）；非 null 时
     * 并入派生集合 —— 新增设备命令只改 JSON 不改 Kotlin，消除手写清单与
     * 工具描述漂移（历史清单保留为底线：manifest 未覆盖的名字如 input/wm/
     * screencap/logcat 等回落语义不变，[AndroidOnlyCommandsConsistencyTest]
     * 锁定差异只增不减）。
     */
    private val manifestAndroidCommands: (() -> Set<String>)? = null
) : CommandSpawner {

    private val commandBuilder = PRootCommandBuilderImpl()

    /** 共享存储桥（与 app TerminalModule / ProotGitCommandRunner 同款约定）。 */
    private val sharedStorage = SharedStorageBridge(
        hostDirProvider = { File(SHARED_STORAGE_HOST_DIR).takeIf { it.isDirectory } }
    )

    /**
     * 最近一次 [spawn] 实际选中的通道（与 [PrivilegedCommandSpawner] 同一诚实性
     * 契约：channel / supportsEnv 在 spawn 后被引擎读取，必须反映真实执行通道）。
     */
    @Volatile
    private var active: CommandSpawner = fallback

    override val channel: String
        get() = active.channel

    override val supportsEnv: Boolean
        get() = active.supportsEnv

    override fun spawn(request: SpawnRequest): SpawnedCommand {
        val ubuntu = resolveUbuntuRoute(request)
        val target: CommandSpawner = if (ubuntu != null) {
            auditRoute(UBUSU_CHANNEL_ID, request.command, null)
            ubuntuSpawner(ubuntu)
        } else {
            // 路由层只断言「降级到宿主链 + 原因」；宿主链具体选了 root-su /
            // shizuku / local-sh 由 PrivilegedCommandSpawner 的下一条审计日志
            // 给出（此刻读 fallback.channel 是 resolve 前的旧值，不诚实）。
            auditRoute(HOST_FALLBACK_ROUTE, request.command, routeFallbackReason(request))
            fallback
        }
        active = target
        return target.spawn(request)
    }

    /** T92（#255）审计日志：TerminalExec 路由决策（Ubuntu 沙箱 vs 宿主降级 + 原因）。 */
    private fun auditRoute(channel: String, command: String, reason: String?) {
        runCatching {
            val why = reason?.let { " reason=$it" } ?: ""
            AppLogger.instance.info(
                LogCategory.TOOL,
                AUDIT_SOURCE,
                "privilege-chain route=$channel$why cmd=${command.logForm()}",
                "privilege-chain", channel
            )
        }
    }

    /** 回落宿主通道的原因（与 resolveUbuntuRoute 的三个否决条件一一对应）。 */
    private fun routeFallbackReason(request: SpawnRequest): String = when {
        !isRootfsReady() -> "rootfs-not-ready"
        isAndroidOnlyCommand(request.command) -> "android-only-command"
        else -> "rootfs-unresolved"
    }

    private fun String.logForm(): String {
        val collapsed = trim().replace(whitespaceRun, " ")
        return if (collapsed.length <= MAX_LOG_CMD_LEN) collapsed
        else collapsed.take(MAX_LOG_CMD_LEN) + "..."
    }

    // ══════════════════════════════════════════════════════════════════
    //  Native Plugin Host 2.0：长驻 Worker 进程（Phase 6，待设备验证）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 在 Ubuntu 沙箱内启动**长驻**进程（stdin 保持打开 —— Plugin Worker 的
     * 换行 JSON IPC 通道）。与 [spawn] 的差异：进程不自动收干退出、
     * stdin 不关闭、不做宿主通道回落（Worker 必须在沙箱里 —— rootfs 未
     * 就绪即失败，不用宿主 node 冒充）。
     *
     * 复用 [spawn] 的全部路由/bind/env 约定（filesDir 下的 host 目录经
     * 同路径 bind 进 guest —— Worker 引导脚本与插件目录的 host 绝对路径
     * 在 guest 内同值可达）。
     *
     * ⚠️ 诚实边界（spec §16.5）：CI 只验证编译与 JVM E2E；沙箱长驻进程的
     * 实机行为（rootfs 就绪度 / bind 映射 / ARM64 node）属**待设备验证**。
     *
     * @param argv guest 视角命令（首词经 guest PATH 解析，如 node）
     * @param cwd host 侧工作目录（必须真实存在；经 planGuestCwd 映射）
     */
    fun spawnLongLived(
        argv: List<String>,
        cwd: File,
        env: Map<String, String> = emptyMap()
    ): Result<Process> {
        if (argv.isEmpty()) {
            return Result.failure(IllegalArgumentException("argv must not be empty"))
        }
        if (!isRootfsReady()) {
            return Result.failure(IllegalStateException("rootfs 未就绪 —— Worker 必须在沙箱内执行，不回落宿主通道"))
        }
        if (!cwd.isDirectory) {
            return Result.failure(IllegalArgumentException("cwd 不存在: ${cwd.absolutePath}"))
        }
        val rootfs = resolveActiveRootfs()
            ?: return Result.failure(IllegalStateException("rootfs 解析失败"))
        val plan = planGuestCwd(cwd.absolutePath)
        val guestEnv = LinkedHashMap<String, String>()
        guestEnv["PATH"] = LinuxEnvironmentManager.GUEST_PATH
        guestEnv["TERM"] = "dumb"
        guestEnv["HOME"] = GuestUserHome.GUEST_PATH
        guestEnv["LANG"] = "C.UTF-8"
        guestEnv["PWD"] = plan.guestCwd
        guestEnv["TMPDIR"] = "/tmp"
        guestEnv.putAll(env)
        val pr = PRootLaunchRequest(
            rootfs = RootfsDescriptor(
                id = "ubuntu",
                distribution = LinuxDistribution.UBUNTU,
                version = null,
                architecture = CpuArchitecture.UNKNOWN,
                location = AbsolutePath(rootfs.absolutePath),
                sizeBytes = null,
                checksum = null,
                readOnly = false
            ),
            executable = argv.first(),
            arguments = argv.drop(1),
            workingDirectory = plan.workingDirectory,
            environment = guestEnv,
            binds = buildBinds(plan),
            fakeRoot = true,
            killOnExit = true
        )
        val wsHost = plan.workspaceHostDir
            ?: defaultWorkspaceDir?.takeIf { it.isDirectory }
            ?: File(rootfs, "workspace").also { runCatching { it.mkdirs() } }
        val command = commandBuilder.build(
            pr,
            prootBinary = AbsolutePath(hostEnvironment.prootBinary.absolutePath),
            rootfsPath = AbsolutePath(rootfs.absolutePath),
            workspacePath = AbsolutePath(wsHost.absolutePath),
            capabilities = capabilities()
        )
        val hostArgv = listOf(command.executable.value) + command.arguments
        return runCatching {
            val pb = ProcessBuilder(hostArgv).redirectErrorStream(false)
            // G4 同款：宿主 env 清空整体替换（不继承 app 进程变量）
            pb.environment().clear()
            pb.environment().putAll(prepareHostEnv())
            pb.start() // stdin 保持打开 —— IPC 通道由调用方管理
        }
    }

    // ══════════════════════════════════════════════════════════════════
    //  路由决策
    // ══════════════════════════════════════════════════════════════════

    /** Ubuntu 路由计划（null = 本次 spawn 回落 Android 通道）。internal 供路由单测（T92/#255）。 */
    internal class UbuntuRoute(
        /** 真实 rootfs 根目录（versions/ 子目录解析结果）。 */
        val rootfs: File
    )

    internal fun resolveUbuntuRoute(request: SpawnRequest): UbuntuRoute? {
        if (!isRootfsReady()) return null
        if (isAndroidOnlyCommand(request.command)) return null
        // cwd 不存在 = 与 ProcessBuilder.directory 语义一致地失败 —— 但那属于
        // spawn 异常而非路由决策，交给 ubuntu 通道抛出（诚实失败）。
        val rootfs = resolveActiveRootfs() ?: return null
        return UbuntuRoute(rootfs)
    }

    /**
     * Android 专有命令检测：首 token 命中即回落宿主通道。
     *
     * 这些二进制只存在于 Android 宿主（/system/bin），在 Ubuntu 里必然
     * "not found"；反向误伤（命令在两边都存在但语义不同）不在集合内 ——
     * ls/cat/echo 等基础命令两边语义一致，进 Ubuntu 无损。
     */
    internal fun isAndroidOnlyCommand(command: String): Boolean {
        val first = command.trim()
            .lineSequence()
            .firstOrNull()
            ?.split(Regex("\\s+"))
            ?.firstOrNull()
            ?.trim('"', '\'', '(', ')')
            ?.substringAfterLast('/')
            ?: return false
        return first in androidOnlyCommands()
    }

    /**
     * S07：生效集合 = 历史手写底线 ∪ manifest 派生（argv[0] 集合）。
     * 历史集合保留全部 25 个名字（零回归：manifest 只增不减）；
     * [AndroidOnlyCommandsConsistencyTest] 锁定两者差异只增不减。
     */
    internal fun androidOnlyCommands(): Set<String> =
        LEGACY_ANDROID_ONLY_COMMANDS + (manifestAndroidCommands?.invoke() ?: emptySet())

    /** rootfs 基目录 → 真实根目录（current 标记 → versions/ 子目录；兼容裸布局）。 */
    private fun resolveActiveRootfs(): File? {
        val marker = File(rootfsDir, CURRENT_MARKER)
        if (marker.isFile) {
            val artifactId = runCatching { marker.readText().trim() }.getOrDefault("")
            if (artifactId.isNotEmpty()) {
                val versionDir = File(rootfsDir, "$VERSIONS_DIR/$artifactId")
                if (versionDir.isDirectory) return versionDir
                return null // 标记损坏 —— 通道不可用，回落宿主
            }
        }
        return rootfsDir.takeIf { File(it, "bin").isDirectory }
    }

    // ══════════════════════════════════════════════════════════════════
    //  Ubuntu 通道（argv 组装 + G4 进程启动）
    // ══════════════════════════════════════════════════════════════════

    private fun ubuntuSpawner(route: UbuntuRoute): CommandSpawner = object : CommandSpawner {
        override val channel = UBUSU_CHANNEL_ID
        override val supportsEnv = true // guest env 经 env trampoline 全量透传（T88）

        override fun spawn(request: SpawnRequest): SpawnedCommand {
            val hostEnv = prepareHostEnv()
            val plan = planGuestCwd(request.cwd)
            val (acceptedEnv, droppedKeys) = filterGuestEnvEntries(request.env)
            val guestEnv = LinkedHashMap<String, String>()
            guestEnv["PATH"] = LinuxEnvironmentManager.GUEST_PATH
            guestEnv["TERM"] = "dumb"
            guestEnv["HOME"] = GuestUserHome.GUEST_PATH
            guestEnv["LANG"] = "C.UTF-8"
            guestEnv["PWD"] = plan.guestCwd
            guestEnv["TMPDIR"] = "/tmp"
            guestEnv.putAll(acceptedEnv)
            // Git 审计 P0-1 根修：git/gh 命令凭据不再走「PAT 注入进程 env」
            // （复合命令后半段与恶意 hooks 可直接读走）——改为一次性
            // GIT_ASKPASS 脚本（PAT 零进 env，凭据只流向 github.com）。
            // 终端通道无法感知进程结束，脚本靠 Issuer 签发时的惰性清扫兜底。
            // 放最后——覆盖调用方拼凑的同名 env。
            val askPass = gitHubTokenProvider?.invoke()?.let {
                com.arox.agent.github.GithubCredentialIssuer.issue(route.rootfs, it)
            }
            val finalGuestEnv = GithubTerminalEnvInjector.inject(
                guestEnv, request.command, askPass?.guestAskPassPath
            )

            val command = buildCommand(route, plan, finalGuestEnv, request)
            val argv = listOf(command.executable.value) + command.arguments
            val pb = ProcessBuilder(argv).redirectErrorStream(false)
            // G4：宿主 env 清空后整体替换（不继承 Android app 进程的任何变量）
            pb.environment().clear()
            pb.environment().putAll(hostEnv)
            if (droppedKeys.isNotEmpty()) {
                runCatching {
                    AppLogger.instance.warn(
                        LogCategory.TOOL, TAG,
                        "env 条目被过滤（TM6：键不合 trampoline 语法 / 值含换行·NUL）：" +
                            droppedKeys.joinToString(",")
                    )
                }
            }
            val proc = try {
                pb.start()
            } catch (e: java.io.IOException) {
                // cwd 不存在等场景：ProcessBuilder 语义原样透传给引擎的 spawn failure
                throw e
            }
            // stdin 保持打开，由 ExecEngine 收尾（写载荷→close / 无载荷直接 close =
            // 原有「spawn 后即 EOF」语义不变）。proot ubuntu 通道 stdin 语义确定真实。
            return PrivilegedCommandSpawner.JvmProcessCommand(proc, stdinSupported = true)
        }
    }

    /** PRoot 宿主前置（PRootHostEnvironment.prepare 的幂等等价 + 兜底）。 */
    private fun prepareHostEnv(): Map<String, String> {
        val snapshot = hostEnvironment.prepare().getOrNull()
            ?.let { hostEnvironment.hostEnv() }
            ?: fallbackHostEnv()
        // PROOT_TMP_DIR / libtalloc.so.2 兜底（共享助手：LD_LIBRARY_PATH 各目录
        // 幂等重建——含 staging 目录；悬空链接删除重建；失败不再静默吞掉，
        // 逐目录 WARN 留痕，下次诊断日志直接可见真实异常）。
        snapshot["PROOT_TMP_DIR"]?.let { dir ->
            val tmp = File(dir)
            if (!tmp.isDirectory) runCatching { tmp.mkdirs() }
        }
        PRootLibtallocStaging.ensure(snapshot, hostEnvironment.prootBinary.absolutePath).forEach { r ->
            if (r.outcome == PRootLibtallocStaging.Outcome.FAILED) {
                AppLogger.instance.warn(
                    LogCategory.TOOL, TAG,
                    "libtalloc.so.2 staging 失败 ${r.dir}：${r.error}"
                )
            }
        }
        return snapshot
    }

    /** prepare 失败时的最小宿主 env（proot 仍可能可跑 —— 交给它给真实错误）。 */
    private fun fallbackHostEnv(): Map<String, String> = mutableMapOf(
        "PROOT_TMP_DIR" to hostEnvironment.prootTmpDir.absolutePath,
        "PROOT_LOADER" to hostEnvironment.loaderBinary.absolutePath,
        "PROOT_NO_SECCOMP" to "1",
        "LD_LIBRARY_PATH" to "${hostEnvironment.stagingDir.absolutePath}:${hostEnvironment.nativeLibraryDir}",
        "PATH" to "/system/bin:/system/xbin:/vendor/bin:/product/bin"
    ).also { env ->
        if (hostEnvironment.loader32Binary.exists()) {
            env["PROOT_LOADER_32"] = hostEnvironment.loader32Binary.absolutePath
        }
    }

    /**
     * 请求 env → 可透传条目 + 被过滤键（internal 供单测锁定过滤口径）。
     *
     * 键与值**双守卫**：值含换行/NUL（旧实现已有的诚实过滤）之外，键不合
     * trampoline 语法（[PRootEnvTrampoline.isLegalKey]，如含 `-`/`.`）同样
     * 过滤 —— 旧实现键不校验，非法键会一路放到 [PRootEnvTrampoline.guestPrefix]
     * 的 `require`，以 [IllegalArgumentException] 穿透 spawn 边界（值的诚实
     * 过滤语义与键的崩溃语义不一致）。顺序保持调用方迭代序。
     */
    internal fun filterGuestEnvEntries(
        env: Map<String, String>
    ): Pair<LinkedHashMap<String, String>, List<String>> {
        val accepted = LinkedHashMap<String, String>()
        val dropped = mutableListOf<String>()
        for ((k, v) in env) {
            val badValue = v.indexOf('\n') >= 0 || v.indexOf('\u0000') >= 0
            if (!PRootEnvTrampoline.isLegalKey(k) || badValue) {
                dropped.add(k)
            } else {
                accepted[k] = v
            }
        }
        return accepted to dropped
    }

    /** guest cwd 计划：guest cwd + 需要追加的 bind 集 + 作为 /workspace bind 的工作区。 */
    internal class GuestCwdPlan(
        val guestCwd: String,
        val extraBinds: List<PRootBind>,
        /** 组装 PRootLaunchRequest.workingDirectory 用的值。 */
        val workingDirectory: WorkspacePath,
        /** 作为 guest /workspace bind 的工作区 host 目录（null = 用默认工作区）。 */
        val workspaceHostDir: File? = null
    )

    /**
     * host cwd → guest cwd 映射（见类 KDoc 的映射表）。
     * cwd 为 null → /workspace（默认工作区存在时）；否则 guest /root。
     */
    internal fun planGuestCwd(cwd: String?): GuestCwdPlan {
        val extraBinds = mutableListOf<PRootBind>()
        if (cwd == null) {
            val ws = defaultWorkspaceDir
            if (ws != null && ws.isDirectory) {
                return GuestCwdPlan(
                    guestCwd = GUEST_WORKSPACE,
                    extraBinds = emptyList(), // 构建器经 workspacePath 参数附加
                    workingDirectory = WORKSPACE_CWD,
                    workspaceHostDir = ws
                )
            }
            return GuestCwdPlan(GUEST_ROOT_HOME, emptyList(), WorkspacePath(GUEST_ROOT_HOME))
        }
        // host 根 `/` → guest /host（HostRootBridge bind）。若按「真实存在的
        // host 目录 → 同路径 bind」走，会得到 bind /:/ —— guest 根被真实系统
        // 覆盖，rootfs 的 /bin/bash 都不复存在，命令必炸。真实系统根在 guest
        // 视角恒定挂 /host。
        if (cwd == "/") {
            return GuestCwdPlan(HostRootBridge.GUEST_PATH, emptyList(), WorkspacePath(HostRootBridge.GUEST_PATH))
        }
        // 共享存储前缀 → /sdcard/**
        val sharedHost = sharedStorage.hostDir()
        if (sharedHost != null && cwd.startsWith(sharedHost.absolutePath)) {
            val rest = cwd.removePrefix(sharedHost.absolutePath)
            val guest = if (rest.isEmpty()) SharedStorageBridge.GUEST_PATH
            else SharedStorageBridge.GUEST_PATH + (if (rest.startsWith("/")) rest else "/$rest")
            return GuestCwdPlan(guest, emptyList(), WorkspacePath(guest))
        }
        // 持久化 home 前缀 → /root/**
        val homeHost = persistentHomeDir
        if (homeHost != null && homeHost.isDirectory && cwd.startsWith(homeHost.absolutePath)) {
            val rest = cwd.removePrefix(homeHost.absolutePath)
            val guest = if (rest.isEmpty()) GUEST_ROOT_HOME
            else GUEST_ROOT_HOME + (if (rest.startsWith("/")) rest else "/$rest")
            return GuestCwdPlan(guest, emptyList(), WorkspacePath(guest))
        }
        // 工作区父目录前缀 → **该工作区** bind 到 /workspace（与 git runner 一致：
        // cwd 指向非默认工作区时 bind 那个工作区，而不是恒 bind 默认工作区 ——
        // 否则模型在 project2 里跑命令却看到 default 的文件）
        val wsParent = defaultWorkspaceDir?.parentFile
        if (wsParent != null && cwd.startsWith(wsParent.absolutePath)) {
            val wsDir = File(cwd)
            return GuestCwdPlan(
                GUEST_WORKSPACE, emptyList(), WORKSPACE_CWD,
                workspaceHostDir = wsDir.takeIf { it.isDirectory } ?: defaultWorkspaceDir
            )
        }
        // ── v3：guest 语义 cwd（cwd 语义统一）──
        // TerminalExec 的 cwd 参数与工具描述（/sdcard → 共享存储、/workspace →
        // 活跃工作区）此前不一致：实现是纯宿主语义，模型按描述传 "/workspace"
        // 会在宿主侧判定不存在 → FileNotFoundException → spawn_failed(126)；
        // 与 TerminalCreate（guest 语义）同名参数语义相反。guest 根前缀在此
        // 接管（优先级在宿主 bind 前缀之后、通用宿主目录之前 —— 宿主真实
        // 存在的路径仍按宿主语义同路径 bind，不改变既有行为）。
        mapGuestStyleCwd(cwd)?.let { return it }
        // 其它真实存在的 host 目录 → 同路径 bind（绝对路径语义不失效）
        val dir = File(cwd)
        if (dir.isDirectory) {
            val bind = PRootBind(AbsolutePath(dir.absolutePath), dir.absolutePath)
            extraBinds.add(bind)
            return GuestCwdPlan(dir.absolutePath, extraBinds, WorkspacePath(dir.absolutePath))
        }
        // 不存在：与 ProcessBuilder.directory(不存在目录) 一致 —— spawn 失败
        throw java.io.FileNotFoundException("cwd does not exist: $cwd")
    }

    /**
     * guest 风格 cwd → [GuestCwdPlan]（/workspace、/sdcard、/root、~/ 前缀）。
     *
     * 四个 guest 根都是宿主 bind 源的镜像，因此可以在宿主侧验证子路径存在性
     * （bind 源目录 = guest 视角的同一物理目录）：
     *  - `/workspace[/…]` → default 工作区（bind 恒等）；
     *  - `/sdcard[/…]`    → 共享存储（/storage/emulated/0）；
     *  - `/root[/…]`、`~[/…]` → 持久化 home（<filesDir>/linux/home）；
     *  - `/host[/…]`      → 真实系统根（宿主 /，[HostRootBridge] bind）。
     *
     * @return null = 不是 guest 风格前缀，或对应 bind 源不可用（交回后续分支
     *         按宿主语义处理/失败）。
     */
    internal fun mapGuestStyleCwd(cwd: String): GuestCwdPlan? {
        val expanded = when {
            cwd == "~" -> GUEST_ROOT_HOME
            cwd.startsWith("~/") -> GUEST_ROOT_HOME + cwd.removePrefix("~")
            else -> cwd
        }
        return when {
            expanded == GUEST_WORKSPACE || expanded.startsWith("$GUEST_WORKSPACE/") -> {
                val ws = defaultWorkspaceDir ?: return null
                if (!ws.isDirectory) return null
                // 子路径存在性按 bind 源验证（宿主目录 = guest 物理目录）。
                val sub = expanded.removePrefix(GUEST_WORKSPACE)
                if (sub.isNotEmpty() && !File(ws, sub.removePrefix("/")).isDirectory) return null
                GuestCwdPlan(
                    expanded, emptyList(),
                    WorkspacePath("workspace:/${sub.removePrefix("/")}").takeIf { sub.isNotEmpty() }
                        ?: WORKSPACE_CWD,
                    workspaceHostDir = ws
                )
            }
            expanded == SharedStorageBridge.GUEST_PATH || expanded.startsWith("${SharedStorageBridge.GUEST_PATH}/") -> {
                val host = sharedStorage.hostDir() ?: return null
                val sub = expanded.removePrefix(SharedStorageBridge.GUEST_PATH)
                if (sub.isNotEmpty() && !File(host, sub.removePrefix("/")).isDirectory) return null
                GuestCwdPlan(expanded, emptyList(), WorkspacePath(expanded))
            }
            expanded == GUEST_ROOT_HOME || expanded.startsWith("$GUEST_ROOT_HOME/") -> {
                val home = persistentHomeDir ?: return null
                if (!home.isDirectory) return null
                val sub = expanded.removePrefix(GUEST_ROOT_HOME)
                if (sub.isNotEmpty() && !File(home, sub.removePrefix("/")).isDirectory) return null
                GuestCwdPlan(expanded, emptyList(), WorkspacePath(expanded))
            }
            // 真实系统根前缀 → /host/**（HostRootBridge bind：guest /host/sub =
            // 宿主 /sub，子路径存在性按宿主根验证）
            expanded == HostRootBridge.GUEST_PATH || expanded.startsWith("${HostRootBridge.GUEST_PATH}/") -> {
                val sub = expanded.removePrefix(HostRootBridge.GUEST_PATH)
                if (sub.isNotEmpty() && !File(sub).isDirectory) return null
                GuestCwdPlan(expanded, emptyList(), WorkspacePath(expanded))
            }
            else -> null
        }
    }

    /** 完整 bind 集（不含工作区 —— 构建器经 workspacePath 参数自行附加）。 */
    internal fun buildBinds(plan: GuestCwdPlan): List<PRootBind> = buildList {
        persistentHomeDir?.takeIf { it.isDirectory }?.let {
            add(PRootBind(AbsolutePath(it.absolutePath), GuestUserHome.GUEST_PATH))
        }
        addAll(SystemBindProfile.STANDARD.toBinds())
        sharedStorage.toBind()?.let { add(it) }
        // 2026-10「整个系统」工作区：真实系统根挂 guest /host（权限门禁仍是
        // 真实的 Android 权限/SELinux —— /host/data 不可读属预期，见 HostRootBridge）
        add(HostRootBridge.toBind())
        addAll(plan.extraBinds)
    }

    /** 组装 PRoot argv：proot -r rootfs -0 --kill-on-exit -b... -w... -E... -- /bin/bash -c cmd。 */
    internal fun buildCommand(
        route: UbuntuRoute,
        plan: GuestCwdPlan,
        guestEnv: Map<String, String>,
        request: SpawnRequest
    ): PRootCommand {
        val wsHost = plan.workspaceHostDir
            ?: defaultWorkspaceDir?.takeIf { it.isDirectory }
            // 无可用工作区：用 rootfs 内部目录占位（bind 仍会创建，无害）
            ?: File(route.rootfs, "workspace").also { runCatching { it.mkdirs() } }
        val pr = PRootLaunchRequest(
            rootfs = RootfsDescriptor(
                id = "ubuntu",
                distribution = LinuxDistribution.UBUNTU,
                version = null,
                architecture = CpuArchitecture.UNKNOWN,
                location = AbsolutePath(route.rootfs.absolutePath),
                sizeBytes = null,
                checksum = null,
                readOnly = false
            ),
            // /bin/bash -c：一次性命令 shell（v1.5.x 修复 —— 旧值 /bin/sh 是
            // Ubuntu 的 dash，模型按提示词「full Linux userland」直觉写 bashism
            //（pipefail / 数组 / 进程替换 / <<< / $'...'）时全部 not found，
            // 是「agent 执行命令出错率特别高」的机制之一；PTY 交互会话一直
            // 用 GUEST_SHELL=/bin/bash，一次性命令对齐同一方言，复合命令 /
            // 管道 / && 语义不变）。
            executable = "/bin/bash",
            arguments = listOf("-c", request.command),
            workingDirectory = plan.workingDirectory,
            environment = guestEnv,
            binds = buildBinds(plan),
            fakeRoot = true,
            killOnExit = true
        )
        return commandBuilder.build(
            pr,
            prootBinary = AbsolutePath(hostEnvironment.prootBinary.absolutePath),
            rootfsPath = AbsolutePath(route.rootfs.absolutePath),
            workspacePath = AbsolutePath(wsHost.absolutePath),
            // T92：探针实测能力门（预取未完成时保守省略 —— 见 PRootCapabilitySource）
            capabilities = capabilities()
        )
    }

    companion object {
        /** Ubuntu 通道标识（TerminalExec 结果的 channel 字段）。 */
        const val UBUSU_CHANNEL_ID = "proot-ubuntu"

        /** T92（#255）审计日志来源与命令截断上限（与 PrivilegeDetector 同一纪律）。 */
        internal const val AUDIT_SOURCE = "ProotCommandSpawner"
        internal const val MAX_LOG_CMD_LEN = 120

        /** 宿主降级路由标记（真实宿主通道由 PrivilegedCommandSpawner 审计补充）。 */
        internal const val HOST_FALLBACK_ROUTE = "host-fallback"
        private val whitespaceRun = Regex("\\s+")

        /** guest 工作区挂载点（与 PTY 会话 / git runner 恒定一致）。 */
        internal const val GUEST_WORKSPACE = "/workspace"

        /** guest 持久化 home。 */
        internal const val GUEST_ROOT_HOME = "/root"

        /** guest 初始 cwd（workspace:/ 根 → /workspace）。 */
        private val WORKSPACE_CWD = WorkspacePath("workspace:/")

        /** rootfs 安装布局（RootfsInstallLayout 语义）。 */
        internal const val CURRENT_MARKER = "current"
        internal const val VERSIONS_DIR = "versions"

        /** host 侧共享存储目录（app 层接线约定）。 */
        private const val SHARED_STORAGE_HOST_DIR = "/storage/emulated/0"

        /**
         * rootfs 就绪的**诚实**判定（与 resolveActiveRootfs 同语义）：
         * current 标记存在且指向的 versions/ 目录真实存在，或裸布局 bin 目录存在。
         *
         * P1 修复（路由/审批口径一致）：DI 层旧的 `current 标记存在` 判定在标记
         * 损坏（指向缺失的 versions/ 目录）时与实际路由分叉 —— 审批弹窗说
         * 「Ubuntu 沙箱执行」，实际回落宿主 shell（resolveActiveRootfs 返回
         * null）。本助手供 isRootfsReady 门禁与审批上下文同源使用。
         */
        fun isRootfsResolvable(rootfsDir: File): Boolean {
            val marker = File(rootfsDir, CURRENT_MARKER)
            if (marker.isFile) {
                val artifactId = runCatching { marker.readText().trim() }.getOrDefault("")
                if (artifactId.isNotEmpty()) {
                    return File(rootfsDir, "$VERSIONS_DIR/$artifactId").isDirectory
                }
                // 空标记：与 resolveActiveRootfs 一致 —— 落到裸布局检查
            }
            return File(rootfsDir, "bin").isDirectory
        }

        /**
         * Android 专有二进制集合（**历史底线**，S07 起保留全量零回归）。
         * 集合刻意保守 —— 只收录 Ubuntu base 里确定不存在、且语义纯 Android 的名字。
         *
         * S07：运行时生效集合 = 本底线 ∪ manifest 派生（intents.json 的
         * argv[0] 集合，见 [androidOnlyCommands] 与构造参数 manifestAndroidCommands）。
         * 底线不删（input/wm/screencap/logcat 等 manifest 未覆盖的名字回落语义
         * 不变）；差异由 [AndroidOnlyCommandsConsistencyTest] 锁定只增不减。
         */
        internal val LEGACY_ANDROID_ONLY_COMMANDS: Set<String> = setOf(
            "am", "pm", "dumpsys", "cmd", "settings", "getprop", "setprop",
            "input", "wm", "screencap", "screenrecord", "service", "logcat",
            "content", "sm", "adb", "fastboot", "uiautomator", "resetprop",
            "magisk", "su", "toybox", "settings-provider", "appops", "atrace"
        )

        /**
         * S07 兼容别名：既有测试与调用方仍按旧名引用历史底线集合
         * （语义 = 仅底线，不含 manifest 派生 —— 一致性测试据此锁定差异）。
         */
        internal val ANDROID_ONLY_COMMANDS: Set<String> = LEGACY_ANDROID_ONLY_COMMANDS
    }
}
