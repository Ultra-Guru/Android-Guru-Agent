package com.apex.agent.di

import android.os.Build
import com.apex.agent.platform.terminal.pty.JniNativePty
import com.apex.agent.platform.terminal.pty.NativePty
import com.apex.agent.platform.terminal.policy.TerminalPolicy
import com.apex.agent.platform.terminal.policy.TerminalPolicyImpl
import com.apex.agent.platform.terminal.linux.CpuArchitecture
import com.apex.agent.platform.terminal.linux.RootfsProvider
import com.apex.agent.platform.terminal.chroot.LinuxChrootBackend
import com.apex.agent.platform.terminal.chroot.SuBinaryLocator
import com.apex.agent.platform.terminal.proot.LinuxPRootBackend
import com.apex.agent.platform.terminal.proot.NativeLibraryPRootBinaryProvider
import com.apex.agent.platform.terminal.proot.PRootBinaryProvider
import com.apex.agent.platform.terminal.proot.PRootCapabilitySource
import com.apex.agent.platform.terminal.proot.PRootHostEnvironment
import com.apex.agent.platform.terminal.runtime.ExecutionBackendRegistry
import com.apex.agent.platform.terminal.runtime.TerminalRuntime
import com.apex.agent.platform.terminal.persistence.SessionMetadataStore
import com.apex.agent.platform.terminal.runtime.TerminalRuntimeImpl
import com.apex.agent.platform.terminal.tools.*
import com.apex.agent.platform.terminal.ubuntu.BundledRootfsSource
import com.apex.agent.platform.terminal.ubuntu.lifecycle.UbuntuLifecycleCoordinator
import com.apex.agent.platform.terminal.ubuntu.ProvisionedRootfsProvider
import com.apex.agent.platform.terminal.ubuntu.RootfsConfigurator
import com.apex.agent.platform.terminal.ubuntu.RootfsHealthInspector
import com.apex.agent.platform.terminal.ubuntu.RootfsInstallLayout
import com.apex.agent.platform.terminal.ubuntu.RootfsMetadataStore
import com.apex.agent.platform.terminal.ubuntu.RootfsProvisioner
import com.apex.agent.platform.terminal.ubuntu.RootfsProvisionerImpl
import com.apex.agent.platform.terminal.ubuntu.RootfsTarget
import com.apex.agent.platform.terminal.ubuntu.UbuntuBootstrapManager
import com.apex.agent.platform.terminal.ubuntu.UbuntuSourcesList
import com.apex.agent.platform.terminal.ubuntu.BasePackageProfile
import com.apex.agent.platform.terminal.ubuntu.BootstrapStateStore
import com.apex.agent.platform.TerminalBridge.GuestBridgeService
import com.apex.agent.platform.terminal.environment.ProxyConfig
import com.apex.agent.platform.TerminalFs.GuestFilesystem
import com.apex.agent.platform.terminal.proot.SharedStorageBridge
import com.apex.agent.platform.terminal.proot.SystemBindProfile
import com.apex.agent.platform.terminal.workspace.AbsolutePath
import com.apex.agent.platform.terminal.workspace.GuestUserHome
import com.apex.agent.platform.terminal.workspace.LinuxWorkspaceManager
import com.apex.agent.platform.terminal.proot.ProotExecutor
import com.apex.agent.platform.terminal.environment.LinuxEnvironmentManager
import com.apex.agent.platform.terminal.health.LinuxEnvironmentHealth
import com.apex.agent.platform.terminal.network.LinuxNetworkProbe
import com.apex.agent.platform.terminal.pkg.LinuxPackageManager
import com.apex.agent.platform.terminal.pkg.PackageOperationLock
import com.apex.agent.platform.terminal.pkg.UbuntuAptPackageManager
import com.apex.agent.core.tools.ToolRegistry
import dagger.Module
import dagger.Provides
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import android.content.Context
import java.io.File
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object TerminalModule {

    /** Bind the [NativePty] interface to the JNI-backed production adapter (Spec §2.2/§44.1). */
    @Provides
    @Singleton
    fun provideNativePty(): NativePty = JniNativePty()

    /**
     * T97（Ubuntu 大重构）：TerminalSettingsStore（字号/亮屏 —— 控制台专属）
     * 已随终端控制台退役删除；环境页在安装进行中自主亮屏。
     *
     * CommandPolicyStore（命令黑白名单）保留 —— 设置中心 terminal/policy 叶
     * 与 [provideTerminalPolicy] 的 dynamicPolicy 共享 "apex_terminal" prefs，
     * 是 **Agent 侧执行门禁**（Agent 工具执行与用户名单共享同一份策略）。
     */
    @Provides
    @Singleton
    fun provideCommandPolicyStore(@ApplicationContext context: Context): com.apex.agent.ui.screen.terminal.CommandPolicyStore =
        com.apex.agent.ui.screen.terminal.CommandPolicyStore(context)


    /**
     * 终端策略接线（设置页黑白名单 → LINE 写入策略层）。
     *
     * 设置中心 terminal/policy 页把用户黑白名单写入 "apex_terminal" prefs
     * （键 cmd_blacklist / cmd_whitelist，值 = 命令头 token 的小写集合）。
     * 此前该配置**从未被任何执行路径消费**（设置页是纯装饰）—— 这里通过
     * [TerminalPolicyImpl] 的 dynamicPolicy 每次检查时实时读取 prefs 接入：
     *
     * - 用户名单为空 → 默认 [CommandPolicy]（DEFAULT_DENYLIST + ALLOW_ALL）
     * - 有黑名单 → 黑名单 **并集** 内置默认危险命令（shutdown/reboot/mkfs/dd/
     *   halt/poweroff 仍被拦截，用户自定义名单是叠加而非替换）
     * - 有白名单（非空）→ ALLOWLIST_ONLY：仅白名单内的命令头允许；复杂命令
     *   （管道/&&/sh -c 等）按 Spec §6 保守拒绝
     *
     * 用户在设置页增删条目后无需重启 —— dynamicPolicy 每次检查重新读 prefs。
     */
    @Provides
    @Singleton
    fun provideTerminalPolicy(@ApplicationContext context: Context): TerminalPolicy {
        val prefs = context.getSharedPreferences("apex_terminal", Context.MODE_PRIVATE)
        return TerminalPolicyImpl(
            dynamicPolicy = {
                val blacklist = prefs.getStringSet("cmd_blacklist", emptySet()).orEmpty()
                val whitelist = prefs.getStringSet("cmd_whitelist", emptySet()).orEmpty()
                if (blacklist.isEmpty() && whitelist.isEmpty()) {
                    null // 未配置 → 构造期默认 CommandPolicy()
                } else {
                    com.apex.agent.platform.terminal.policy.CommandPolicy(
                        mode = if (whitelist.isNotEmpty())
                            com.apex.agent.platform.terminal.policy.CommandPolicyMode.ALLOWLIST_ONLY
                        else
                            com.apex.agent.platform.terminal.policy.CommandPolicyMode.ALLOW_ALL,
                        allowlist = whitelist,
                        // 并集默认危险命令：用户的黑名单叠加内置名单（更安全），
                        // 用户没配置时这里不会到达（null 分支已回退默认）。
                        denylist = com.apex.agent.platform.terminal.policy.DefaultCommandPolicy.DEFAULT_DENYLIST + blacklist
                    )
                }
            }
        )
    }

    /** Persistence store for crash recovery (Spec §39). Stores session JSON in app files dir. */
    @Provides
    @Singleton
    fun provideSessionMetadataStore(@ApplicationContext context: Context): SessionMetadataStore =
        SessionMetadataStore(java.io.File(context.filesDir, "atr-sessions"))

    // ═══════════════════════════════════════════════════════════════════════
    // T73: Linux (PRoot + Ubuntu RootFS) 生产栈接线 —— P71 后端 + T72 provisioner
    // 首次接入生产 DI。此前整个 Linux 栈只在测试中构造，生产不可达（T73-audit G2）。
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * PRoot 宿主环境：nativeLibraryDir 定位 libproot.so；filesDir 落 staging
     * （libtalloc.so.2 SONAME 链接）；cacheDir 落 proot 临时目录（Android /tmp 不可写）。
     */
    @Provides
    @Singleton
    fun providePRootHostEnvironment(@ApplicationContext context: Context): PRootHostEnvironment =
        PRootHostEnvironment(
            nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
            baseDir = context.filesDir,
            cacheDir = context.cacheDir
        )

    /**
     * 设备架构 → rootfs 目标。注意诚实性：Ubuntu Base 24.04 官方只发布
     * arm64/amd64/armhf —— 三者均已内置打包（BundledRootfsSource 注册表）；
     * 其余架构（x86/riscv64）返回真实值，BundledRootfsSource.resolve 会如实失败
     * （UNSUPPORTED_ARCHITECTURE），绝不静默装一个跑不起来的 rootfs。
     */
    @Provides
    @Singleton
    fun provideRootfsTarget(): RootfsTarget {
        val arch = Build.SUPPORTED_ABIS.firstOrNull()
            ?.let { RootfsTarget.fromAndroidAbi(it) }
            ?: CpuArchitecture.UNKNOWN
        return RootfsTarget(distribution = "ubuntu", version = "24.04", architecture = arch)
    }

    /** T83/T84：内置档案源单例 —— provisioner 的 source 与协调器的注册表指纹
     *  端口（warmUp 新鲜度迁移）共用同一实例/同一注册表。档案本体：APK jniLibs
     *  伪 .so（libubuntu-rootfs.so，安装时解出到 nativeLibraryDir；构建期由
     *  scripts/fetch_rootfs.sh 拉取并双重校验 —— 运行时下载安装流程已随产品
     *  决策移除，基础环境零网络）。 */
    @Provides
    @Singleton
    fun provideBundledRootfsSource(
        @ApplicationContext context: Context
    ): BundledRootfsSource = BundledRootfsSource(
        nativeLibraryDir = context.applicationInfo.nativeLibraryDir ?: ""
    )

    /** T82（Termux 基线 §3.5/§3.6/§9.2）：DNS 注入（Android LinkProperties —— 此前
     *  DI 未传，public-DNS fallback 在 DNS 受限网络直接失败）；locale.gen（zh_CN/
     *  en_US —— locales 包 postinst 自动生成）；timezone（Android 当前时区写入
     *  /etc/timezone，tzdata postinst 生效）。
     *
     *  P1（DNS 快照刷新）：抽为独立 Provider —— 协调器的 dnsRefreshFn 端口需要
     *  同一实例（ensureReady 短路前对宿主 DNS，切网自愈；见
     *  RootfsConfigurator.refreshDnsIfChanged）。 */
    @Provides
    @Singleton
    fun provideRootfsConfigurator(
        @ApplicationContext context: Context
    ): RootfsConfigurator = RootfsConfigurator(
        dnsServers = { resolveAndroidDnsServers(context) },
        // Android 上只采用平台过滤后的 system: 锚点。普通 host bundle 若存在，
        // 不能绕开 AndroidCAStore 对用户停用系统 CA 的过滤。
        hostCaBundle = { null },
        localeGen = listOf("zh_CN.UTF-8 UTF-8", "en_US.UTF-8 UTF-8"),
        timezone = java.util.TimeZone.getDefault().id,
        // 对话实录 #14：宿主补充组注入 guest /etc/group —— 消除 PRoot 启动时
        // “groups: cannot find name for group ID 3003/9997/…” 六行刷屏噪音。
        // 采集端用 /proc/self/status 的 Groups: 行（内核态真值、全版本可读；
        // android.system.Os 无 getgroups —— CI 实测该引用不可解析）。
        // 读取失败（极端环境）时静默回退空列表（configure 不动作）。
        hostSupplementaryGids = {
            runCatching {
                RootfsConfigurator.parseSupplementaryGids(
                    java.io.File("/proc/self/status").readText()
                )
            }.getOrDefault(emptyList())
        },
        // T99: use Android's effective CA store, not raw system cert files.
        // AndroidCAStore filters disabled system anchors; RootfsConfigurator imports
        // only `system:` aliases so user-added CAs never enter the guest bundle.
        androidCaStore = {
            runCatching {
                java.security.KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }
            }.getOrNull()
        }
    )

    @Provides
    @Singleton
    fun provideRootfsProvisioner(
        @ApplicationContext context: Context,
        target: RootfsTarget,
        bundledSource: BundledRootfsSource,
        configurator: RootfsConfigurator
    ): RootfsProvisioner {
        val layout = RootfsInstallLayout.under(
            AbsolutePath(File(context.filesDir, "rootfs/ubuntu").absolutePath)
        )
        return RootfsProvisionerImpl(
            source = bundledSource,
            validator = null,                       // 布局校验由 health inspector 承担（T72）
            layout = layout,
            metadataStore = RootfsMetadataStore(File(layout.metadataFile.value)),
            configurator = configurator,
            healthCheck = RootfsHealthInspector(expectedArch = target.architecture)
        )
    }

    /** T82：Android 系统 DNS（ConnectivityManager LinkProperties；无权限/无网络 → 空 → 兑底链）。 */
    private fun resolveAndroidDnsServers(context: Context): List<String> =
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            val linkProps = cm?.activeNetwork?.let { cm.getLinkProperties(it) }
            linkProps?.dnsServers?.mapNotNull { it.hostAddress } ?: emptyList()
        }.getOrDefault(emptyList())

    /** RootfsProvider 门面（LinuxPRootBackend 的只读视图；见 ProvisionedRootfsProvider §21）。
     *  T81 CI fix: 返回接口类型 —— Dagger 需要接口绑定（LinuxExecutionContextFactory 等
     *  注入点依赖 RootfsProvider 抽象，此前只有具体类绑定 → MissingBinding）。 */
    @Provides
    @Singleton
    fun provideRootfsProvider(
        provisioner: RootfsProvisioner
    ): RootfsProvider = ProvisionedRootfsProvider(provisioner)

    /** libproot.so 定位 + ELF 架构校验（字节级）+ --version 探测（诊断性，不阻断）。
     *  T81 CI fix: 返回接口类型（PRootBinaryProvider）—— 与 RootfsProvider 同理，
     *  LinuxExecutionContextFactory / UbuntuAptPackageManager / LinuxPRootBackend 均
     *  依赖接口注入，具体类绑定无法满足。 */
    @Provides
    @Singleton
    fun providePRootBinaryProvider(
        hostEnv: PRootHostEnvironment
    ): PRootBinaryProvider = NativeLibraryPRootBinaryProvider(
        hostEnv = hostEnv,
        supportedAbis = { Build.SUPPORTED_ABIS.toList() }
    )

    /** T99: tool-triggered only; construction and backend availability never exec PRoot. */
    @Provides
    @Singleton
    fun providePRootSmokeProbe(
        binaryProvider: PRootBinaryProvider,
        rootfsProvider: RootfsProvider,
        hostEnv: PRootHostEnvironment
    ): com.apex.agent.platform.terminal.proot.PRootSmokeProbe =
        com.apex.agent.platform.terminal.proot.PRootSmokeProbe(
            binaryProvider = binaryProvider,
            rootfsProvider = rootfsProvider,
            hostEnvironment = { hostEnv.prepare().getOrNull()?.let { hostEnv.hostEnv() } }
        )

    /**
     * T92（D5 完成度）：argv 能力源 —— app 模块三类 argv 构造点
     * （ProotCommandSpawner / ProotGitCommandRunner / ProotMcpProcessLauncher）
     * 的非挂起能力读取桥。构造即后台预取（provider 记忆化，无重复 exec）；
     * 预取窗口内读取 = 保守省略基线（省略形状在任何 proot 上均合法）。
     */
    @Provides
    @Singleton
    fun providePRootCapabilitySource(
        provider: PRootBinaryProvider
    ): PRootCapabilitySource = PRootCapabilitySource(provider)

    /**
     * T75: Linux workspace 管理 —— per-session 隔离文件区（bind → guest /workspace）。
     * legacyDir = P71/T73 的单 workspace 目录（首次使用时原子迁移为 default）。
     */
    @Provides
    @Singleton
    fun provideLinuxWorkspaceManager(@ApplicationContext context: Context): LinuxWorkspaceManager =
        LinuxWorkspaceManager(
            rootDir = File(context.filesDir, "linux/workspaces"),
            legacyDir = File(context.filesDir, "linux/workspace")
        )

    /**
     * T75: Guest 用户 home —— host 侧持久目录 bind → guest /root。
     * 用户数据与 rootfs 镜像分离：rootfs 换版本/重装不丢 /root 下的文件。
     */
    @Provides
    @Singleton
    fun provideGuestUserHome(@ApplicationContext context: Context): GuestUserHome =
        GuestUserHome(File(context.filesDir, "linux/home"))

    /**
     * P71 Linux 后端：availability() 三态（Ready/NeedsRootfs/Failed）+
     * prepare() → SpawnSpec（forkpty → execv(libproot.so … /bin/bash -i)）。
     * T75: workspace 经 LinuxWorkspaceManager 解析（per-session 隔离 + 懒创建）；
     * 用户 home 经 GuestUserHome 持久化 bind → guest /root。
     */
    @Provides
    @Singleton
    fun provideLinuxPRootBackend(
        binaryProvider: PRootBinaryProvider,
        rootfsProvider: RootfsProvider,
        workspaces: LinuxWorkspaceManager,
        userHome: GuestUserHome,
        hostEnv: PRootHostEnvironment,
        sharedStorage: SharedStorageBridge,
        configurator: RootfsConfigurator
    ): LinuxPRootBackend = LinuxPRootBackend(
        binaryProvider = binaryProvider,
        rootfsProvider = rootfsProvider,
        workspaces = workspaces,
        userHome = userHome,
        hostEnv = hostEnv,
        // T82：系统级 bind（/proc /dev /sys，proot-distro 语义 —— procps 在 guest 内
        // 真实可用）+ 共享存储桥（授权可用时 → guest /sdcard；不可用 → 不 bind）。
        systemBinds = SystemBindProfile.STANDARD,
        sharedStorage = sharedStorage,
        caRepair = { root ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                configurator.repairCaIfMissing(root)
            }
        }
    )

    /**
     * T82：共享存储桥（termux-setup-storage 等价物）。Android 无权限时
     * `/storage/emulated/0` 不可列 → [SharedStorageBridge] 返回 null bind ——
     * 诚实降级，绝不伪造空目录。
     */
    @Provides
    @Singleton
    fun provideSharedStorageBridge(): SharedStorageBridge =
        SharedStorageBridge(
            hostDirProvider = { File("/storage/emulated/0").takeIf { it.isDirectory } }
        )

    /**
     * T98：su 二进制定位器（chroot 后端 Root 门禁探测；只 stat 不 exec ——
     * 授权弹窗副作用见 SuBinaryLocator KDoc）。
     */
    @Provides
    @Singleton
    fun provideSuBinaryLocator(): SuBinaryLocator = SuBinaryLocator()

    @Provides
    @Singleton
    fun provideSuAuthorizationCache(
        @ApplicationContext context: android.content.Context
    ): com.apex.agent.platform.terminal.chroot.SuAuthorizationCache =
        com.apex.agent.platform.terminal.chroot.SuAuthorizationCache(outputDir = context.cacheDir)

    /**
     * T98：chroot 后端 —— 与 PRoot 后端共享同一 rootfs / workspace 池 / 持久化
     * home / guest env 基线（双模式数据互通）；仅 su + mount + chroot 的
     * spawn 路径不同。见 LinuxChrootBackend KDoc 双模式定位表。
     */
    @Provides
    @Singleton
    fun provideLinuxChrootBackend(
        suLocator: SuBinaryLocator,
        authorizationCache: com.apex.agent.platform.terminal.chroot.SuAuthorizationCache,
        rootfsProvider: RootfsProvider,
        workspaces: LinuxWorkspaceManager,
        userHome: GuestUserHome,
        sharedStorage: SharedStorageBridge,
        configurator: RootfsConfigurator
    ): LinuxChrootBackend = LinuxChrootBackend(
        suLocator = suLocator,
        authorizationCache = authorizationCache,
        rootfsProvider = rootfsProvider,
        workspaces = workspaces,
        userHome = userHome,
        sharedStorage = sharedStorage,
        // T99 审计修复：显式 chroot create 绕过 ensureUbuntuSession 的 dnsRefreshFn
        // 修复路径，须在 prepare 阶段补齐存量 rootfs 缺失 CA（幂等、host bundle 优先）。
        caRepair = { root ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                configurator.repairCaIfMissing(root)
            }
        }
    )

    /**
     * 后端注册表：linux-ubuntu（默认，PRoot）+ linux-ubuntu-chroot（真 Root 设备
     * 的原生通道，T98）。首位 = 默认后端不变；chroot 由 Agent 经
     * TerminalBackends 发现、TerminalCreate 显式选择（不隐式自动切换 ——
     * 见 LinuxChrootBackend KDoc 的诚实性取舍）。
     */
    @Provides
    @Singleton
    fun provideExecutionBackendRegistry(
        linuxBackend: LinuxPRootBackend,
        chrootBackend: LinuxChrootBackend
    ): ExecutionBackendRegistry = ExecutionBackendRegistry.of(
        linuxBackend,
        chrootBackend
    )

    /** TerminalRuntime —— T73: 注入后端注册表，create(backendId=…) 路由生效。
     *  T75: 注入 workspaceBinder（LinuxWorkspaceManager）—— 会话创建/关闭时
     *  维护活跃绑定计数（workspace delete 门禁）。
     *  T91（D2-D4）：创建即安装进 TerminalRuntimeRegistry —— TerminalService
     *  （specialUse 前台服务）由此取得同一单例；AIDL 消费路径见 TerminalServiceClient）。 */
    @Provides
    @Singleton
    fun provideTerminalRuntime(
        @ApplicationContext context: android.content.Context,
        native: NativePty,
        policy: TerminalPolicy,
        store: SessionMetadataStore,
        backends: ExecutionBackendRegistry,
        workspaceBinder: LinuxWorkspaceManager,
        provisioner: RootfsProvisioner
    ): TerminalRuntime {
        // #F-⑰：native VT 引擎黑匣子接线（幂等）—— 上一次未干净收尾的 feed
        // trail 在此归因（logcat + .crash 留档）；必须在首个引擎创建前调用。
        com.apex.agent.vtnative.VtFeedTrail.install(java.io.File(context.filesDir, "logs"))
        return TerminalRuntimeImpl(
            native, policy,
            backendRegistry = backends,
            persistenceStore = store,
            workspaceBinder = workspaceBinder,
            // T81 (U-10)：rootfs 活跃会话绑定（provisioner.remove 门禁）。
            rootfsBinder = com.apex.agent.platform.terminal.ubuntu.RootfsUsageBinderImpl(provisioner),
            // T82：Shell Marker Protocol —— 每个前台 job 携带 OSC 633 marker（真实
            // 退出码 + jobId）；prompt 启发式降级为 fallback。生产默认开启。
            enableShellMarkers = true
        ).also {
            // T91 (D2–D4)：AIDL 终端服务注册 —— 首个 Runtime 创建后立即可被
            // 外部进程绑定（Operit 对齐）；与 #F-⑰ 前置黑匣子接线共同生效。
            com.apex.agent.platform.terminal.service.TerminalRuntimeRegistry.install(it)
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // T76: Ubuntu Linux Environment Productionization —
    // Package Manager + Environment + Network + Bootstrap + Health 全链路接线。
    // 复用 P71 proot / T72 rootfs / T75 workspace+home 既有单例，新增 T76 组件。
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * T76: rootfs base 目录（`<filesDir>/rootfs/ubuntu`）—— apt lock / bootstrap lock /
     * bootstrap state file 的稳定落点。与 [provideRootfsProvisioner] 的 layout.baseDir 同路径。
     */
    @Provides
    @Singleton
    fun provideRootfsBaseDir(@ApplicationContext context: Context): File =
        File(context.filesDir, "rootfs/ubuntu")

    /** T76: ProotExecutor —— apt / bootstrap / network probe 的非交互执行底座（P71）。 */
    @Provides
    @Singleton
    fun provideProotExecutor(hostEnv: PRootHostEnvironment): ProotExecutor =
        ProotExecutor(hostEnv = {
            hostEnv.prepare().getOrThrow()
            hostEnv.hostEnv()
        })

    /** T76: LinuxEnvironmentManager —— 三层 env 模型（host/proot/guest）+ apt env 变体。
     *
     *  T82（基线 §9.3）：Android 系统代理（JVM system properties —— 部分 ROM/WiFi
     *  代理下发在此）注入 guest http(s)_proxy；未设置 → null（直连，历史行为）。 */
    @Provides
    @Singleton
    fun provideLinuxEnvironmentManager(): LinuxEnvironmentManager {
        val proxyHost = System.getProperty("http.proxyHost")
        val proxyPort = System.getProperty("http.proxyPort")?.toIntOrNull()
        val proxy = if (!proxyHost.isNullOrBlank() && proxyPort != null && proxyPort > 0) {
            ProxyConfig(host = proxyHost, port = proxyPort)
        } else null
        return LinuxEnvironmentManager(proxy = proxy)
    }

    /** T81 (D-6/§34)：Linux 执行上下文工厂 —— 交互会话与 apt 共享的单一解析点。 */
    @Provides
    @Singleton
    fun provideLinuxExecutionContextFactory(
        binaryProvider: PRootBinaryProvider,
        rootfsProvider: RootfsProvider,
        workspaces: LinuxWorkspaceManager,
        userHome: GuestUserHome,
        hostEnv: PRootHostEnvironment,
        environment: LinuxEnvironmentManager
    ): com.apex.agent.platform.terminal.proot.LinuxExecutionContextFactory =
        com.apex.agent.platform.terminal.proot.LinuxExecutionContextFactory(
            binaryProvider, rootfsProvider, workspaces, userHome, hostEnv, environment
        )

    /** T81 (D-7/§29)：环境能力真实探测（which + --version，TTL 缓存）。 */
    @Provides
    @Singleton
    fun provideLinuxCapabilityProbe(
        contextFactory: com.apex.agent.platform.terminal.proot.LinuxExecutionContextFactory,
        executor: ProotExecutor
    ): com.apex.agent.platform.terminal.environment.LinuxCapabilityProbe =
        com.apex.agent.platform.terminal.environment.LinuxCapabilityProbe(contextFactory, executor)

    /** T81 (D-7/§30)：单轮自动修复编排（detect → repair once → verify）。 */
    @Provides
    @Singleton
    fun provideEnvironmentRepairService(
        health: LinuxEnvironmentHealth,
        linuxPackageManager: com.apex.agent.platform.terminal.pkg.LinuxPackageManager,
        provisioner: RootfsProvisioner,
        capabilityProbe: com.apex.agent.platform.terminal.environment.LinuxCapabilityProbe
    ): com.apex.agent.platform.terminal.health.EnvironmentRepairService =
        com.apex.agent.platform.terminal.health.EnvironmentRepairService(
            health, linuxPackageManager, provisioner, capabilityProbe
        )

    /**
     * T82: Ubuntu 产品级生命周期编排器 —— Install → Bootstrap → Capability → READY
     * 的单一产品入口。App 启动 warmUp（恢复，绝不下载）；Agent/UI ensureReady（按需拉起）。
     *
     * bootstrap/probe/repair 以函数端口注入（适配既有单例，不建第二套抽象）：
     *  - bootstrapFn ← UbuntuBootstrapManager.bootstrap（幂等/续跑/Busy 语义原样透传）
     *  - bootstrapStateFn ← UbuntuBootstrapManager.state().name
     *  - probeFn ← LinuxCapabilityProbe.probeAll()
     *  - repairFn ← EnvironmentRepairService.autoRepair()
     */
    @Provides
    @Singleton
    fun provideUbuntuLifecycleCoordinator(
        provisioner: RootfsProvisioner,
        bootstrap: UbuntuBootstrapManager,
        capabilityProbe: com.apex.agent.platform.terminal.environment.LinuxCapabilityProbe,
        repairService: com.apex.agent.platform.terminal.health.EnvironmentRepairService,
        bundledSource: BundledRootfsSource,
        configurator: RootfsConfigurator,
        target: RootfsTarget
    ): UbuntuLifecycleCoordinator {
        return UbuntuLifecycleCoordinator(
            provisioner = provisioner,
            bootstrapFn = { force, timeoutMs ->
                when (val r = bootstrap.bootstrap(force, timeoutMs)) {
                    is UbuntuBootstrapManager.BootstrapResult.Ready ->
                        UbuntuLifecycleCoordinator.BootstrapStageResult(
                            UbuntuLifecycleCoordinator.BootstrapOutcome.READY, "READY"
                        )
                    is UbuntuBootstrapManager.BootstrapResult.AlreadyReady ->
                        UbuntuLifecycleCoordinator.BootstrapStageResult(
                            UbuntuLifecycleCoordinator.BootstrapOutcome.ALREADY_READY, r.state.name
                        )
                    is UbuntuBootstrapManager.BootstrapResult.InProgress ->
                        UbuntuLifecycleCoordinator.BootstrapStageResult(
                            UbuntuLifecycleCoordinator.BootstrapOutcome.IN_PROGRESS, r.state.name
                        )
                    is UbuntuBootstrapManager.BootstrapResult.Failed ->
                        UbuntuLifecycleCoordinator.BootstrapStageResult(
                            UbuntuLifecycleCoordinator.BootstrapOutcome.FAILED,
                            r.partialState.name, r.failedStage, r.error.message
                        )
                    is UbuntuBootstrapManager.BootstrapResult.Cancelled ->
                        UbuntuLifecycleCoordinator.BootstrapStageResult(
                            UbuntuLifecycleCoordinator.BootstrapOutcome.CANCELLED, r.partialState.name
                        )
                    is UbuntuBootstrapManager.BootstrapResult.Busy ->
                        UbuntuLifecycleCoordinator.BootstrapStageResult(
                            UbuntuLifecycleCoordinator.BootstrapOutcome.BUSY, null, null, r.message
                        )
                }
            },
            bootstrapStateFn = { bootstrap.state().name },
            bootstrapProgressFn = {
                bootstrap.progress().let { flow ->
                    kotlinx.coroutines.flow.flow {
                        flow.collect { e ->
                            emit(
                                UbuntuLifecycleCoordinator.BootstrapProgressEvent(
                                    stage = e.stage,
                                    message = when (e) {
                                        is UbuntuBootstrapManager.BootstrapProgress.StageStarted -> e.message
                                        is UbuntuBootstrapManager.BootstrapProgress.StageCompleted -> "stage completed (${e.durationMs}ms)"
                                        is UbuntuBootstrapManager.BootstrapProgress.StageFailed -> e.reason
                                        is UbuntuBootstrapManager.BootstrapProgress.OverallCompleted -> "bootstrap completed (${e.state.name})"
                                    }
                                )
                            )
                        }
                    }
                }
            },
            probeFn = {
                capabilityProbe.probeAll().map { r ->
                    UbuntuLifecycleCoordinator.CapabilityEntry(
                        name = r.capability,
                        status = r.status.name,
                        version = r.version,
                        aptPackage = r.aptPackage,
                        detail = r.detail
                    )
                }
            },
            repairFn = { repairService.autoRepair().let { rr ->
                UbuntuLifecycleCoordinator.RepairOutcome(
                    actions = rr.repaired.map { "${it.dimension}: ${it.action} → ${it.outcome}" },
                    verifiedHealthy = rr.verifiedHealthy,
                    detail = rr.verification?.summary
                )
            } },
            // removeRootfs() 后复位 bootstrap.json —— 防重装时 ALREADY_READY 短路跳过引导。
            bootstrapResetFn = { bootstrap.reset().getOrThrow() },
            // T84：注册表指纹端口 —— warmUp 新鲜度迁移（APK 换档案 → 删旧装新，
            // 防 AlreadyReady 短路把旧 rootfs 永久钉死）。
            bundledChecksumFn = { bundledSource.registryChecksumFor(target) },
            // P1（DNS 快照刷新）：ensureReady 短路前对一次宿主 DNS，切网自愈
            //（resolv.conf 是安装时刻快照，不刷新则切网后 guest DNS 全灭）。
            // READY 短路和降级重试均会调用此端口：顺手修复确实缺失的
            // 存量 CA bundle，优先保留完整 rootfs 自带证书；无可信源则不动作。
            dnsRefreshFn = {
                provisioner.current()?.location?.let { loc ->
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val root = java.io.File(loc.value)
                        configurator.repairCaIfMissing(root)
                        configurator.refreshDnsIfChanged(root)
                    }
                } ?: false
            },
            // ★ 能力探测缓存失效：bootstrap 实际执行后（BASE_PACKAGES 安装 /
            // dpkg --configure -a 自愈）清 LinuxCapabilityProbe 的 5min TTL 缓存，
            // READY 快照不再挂着过期的 BROKEN（半装 git 修复后立即翻 AVAILABLE）。
            probeInvalidateFn = { capabilityProbe.invalidate() },
            target = target
        )
    }

    /** T76: PackageOperationLock —— apt/dpkg 写串行化（进程内 Mutex + 跨实例 OS 文件锁）。 */
    @Provides
    @Singleton
    fun providePackageOperationLock(rootfsBaseDir: File): PackageOperationLock =
        PackageOperationLock(rootfsHostDirProvider = { rootfsBaseDir })

    /**
     * T76: UbuntuAptPackageManager —— 生产 apt 包管理器。
     * 经 ProotExecutor → PRoot → Ubuntu rootfs，与交互式 terminal session 共享 dpkg database。
     */
    @Provides
    @Singleton
    fun provideUbuntuAptPackageManager(
        executor: ProotExecutor,
        binaryProvider: PRootBinaryProvider,
        rootfsProvider: RootfsProvider,
        userHome: GuestUserHome,
        hostEnv: PRootHostEnvironment,
        workspaces: LinuxWorkspaceManager,
        environment: LinuxEnvironmentManager,
        lock: PackageOperationLock,
        contextFactory: com.apex.agent.platform.terminal.proot.LinuxExecutionContextFactory
    ): UbuntuAptPackageManager = UbuntuAptPackageManager(
        executor = executor,
        binaryProvider = binaryProvider,
        rootfsProvider = rootfsProvider,
        userHome = userHome,
        hostEnv = hostEnv,
        workspaces = workspaces,
        environment = environment,
        lock = lock,
        contextFactory = contextFactory
    )

    /** 把 [UbuntuAptPackageManager] 暴露为 [LinuxPackageManager] 接口（工具层依赖抽象）。 */
    @Provides
    @Singleton
    fun provideLinuxPackageManager(apt: UbuntuAptPackageManager): LinuxPackageManager = apt

    /** T76: LinuxNetworkProbe —— DNS/HTTP/HTTPS/APT_REPOSITORY 分维诊断。 */
    @Provides
    @Singleton
    fun provideLinuxNetworkProbe(
        rootfsProvider: RootfsProvider,
        aptManager: LinuxPackageManager,
        target: RootfsTarget
    ): LinuxNetworkProbe = LinuxNetworkProbe(
        rootfsProvider = rootfsProvider,
        aptManager = aptManager,
        probeHostProvider = { LinuxNetworkProbe.defaultProbeHostFor(target.architecture) }
    )

    /** T76: UbuntuSourcesList —— 架构感知、幂等的 apt 源配置器。 */
    @Provides
    @Singleton
    fun provideUbuntuSourcesList(): UbuntuSourcesList = UbuntuSourcesList()

    /** T76: BasePackageProfile —— bootstrap 默认安装的 CLI 基础包清单。 */
    @Provides
    @Singleton
    fun provideBasePackageProfile(): BasePackageProfile = BasePackageProfile.DEFAULT

    /** T76: BootstrapStateStore —— bootstrap 状态机持久化（崩溃恢复用）。 */
    @Provides
    @Singleton
    fun provideBootstrapStateStore(rootfsBaseDir: File): BootstrapStateStore =
        BootstrapStateStore(File(rootfsBaseDir, "bootstrap.json"))

    /**
     * T76: UbuntuBootstrapManager —— rootfs→sources→network→apt-update→base-packages→READY
     * 状态机。幂等 + 并发安全 + 崩溃恢复。
     */
    @Provides
    @Singleton
    fun provideUbuntuBootstrapManager(
        provisioner: RootfsProvisioner,
        aptManager: LinuxPackageManager,
        networkProbe: LinuxNetworkProbe,
        sourcesList: UbuntuSourcesList,
        baseProfile: BasePackageProfile,
        stateStore: BootstrapStateStore,
        rootfsBaseDir: File
    ): UbuntuBootstrapManager = UbuntuBootstrapManager(
        provisioner = provisioner,
        aptManager = aptManager,
        networkProbe = networkProbe,
        sourcesList = sourcesList,
        baseProfile = baseProfile,
        stateStore = stateStore,
        rootfsHostDirProvider = { rootfsBaseDir }
    )

    /**
     * T76: LinuxEnvironmentHealth —— 统一健康门面（6 维度 + bootstrap）。
     */
    @Provides
    @Singleton
    fun provideLinuxEnvironmentHealth(
        provisioner: RootfsProvisioner,
        prootBackend: LinuxPRootBackend,
        networkProbe: LinuxNetworkProbe,
        aptManager: LinuxPackageManager,
        bootstrapManager: UbuntuBootstrapManager,
        workspaceManager: LinuxWorkspaceManager,
        guestUserHome: GuestUserHome,
        target: RootfsTarget
    ): LinuxEnvironmentHealth = LinuxEnvironmentHealth(
        rootfsProvisioner = provisioner,
        prootBackend = prootBackend,
        networkProbe = networkProbe,
        aptManager = aptManager,
        bootstrapManager = bootstrapManager,
        workspaceManager = workspaceManager,
        guestUserHome = guestUserHome,
        rootfsHealthInspector = RootfsHealthInspector(expectedArch = target.architecture)
    )

    // ───────── P83 (T4): Ubuntu 开发环境闭环 —— Project → Analyzer → Ubuntu → Toolchain ─────────

    /**
     * P83: ProjectEnvironmentAnalyzer —— workspace 标记文件扫描（python/node/jdk/cpp/
     * rust/go profile → requirements）。PR#66 以来首次接入生产 DI。
     */
    @Provides
    @Singleton
    fun provideProjectEnvironmentAnalyzer(): com.apex.agent.platform.terminal.environment.ProjectEnvironmentAnalyzer =
        com.apex.agent.platform.terminal.environment.DefaultProjectEnvironmentAnalyzer(
            com.apex.agent.platform.terminal.environment.BuiltInProfileRegistry()
        )

    /**
     * P83: ProjectEnvironmentCoordinator —— Ubuntu 就绪 → 项目分析 → 能力探测 →
     * 缺失工具链批量 apt install → 复测。Agent 入口：TerminalWorkspaceEnvironment。
     */
    @Provides
    @Singleton
    fun provideProjectEnvironmentCoordinator(
        analyzer: com.apex.agent.platform.terminal.environment.ProjectEnvironmentAnalyzer,
        capabilityProbe: com.apex.agent.platform.terminal.environment.LinuxCapabilityProbe,
        packageManager: LinuxPackageManager,
        ubuntuLifecycle: com.apex.agent.platform.terminal.ubuntu.lifecycle.UbuntuLifecycleCoordinator,
        workspaceManager: LinuxWorkspaceManager
    ): com.apex.agent.platform.terminal.environment.ProjectEnvironmentCoordinator =
        com.apex.agent.platform.terminal.environment.ProjectEnvironmentCoordinator(
            analyzer = analyzer,
            probe = capabilityProbe,
            packageManager = packageManager,
            lifecycle = ubuntuLifecycle,
            workspaces = workspaceManager
        )

    // ═══════════════════════════════════════════════════════════════════════
    // T82: Terminal 全能力增强 —— guest fs API + apexctl 桥（Termux 基线 §4.8/§11）
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * T82: GuestFilesystem —— 结构化 guest 文件操作（base64 二进制安全 +
     * 写沙箱）。与 apt/交互会话共享 rootfs/workspace/home（同 contextFactory）。
     */
    @Provides
    @Singleton
    fun provideGuestFilesystem(
        contextFactory: com.apex.agent.platform.terminal.proot.LinuxExecutionContextFactory,
        executor: ProotExecutor
    ): GuestFilesystem = GuestFilesystem(
        contextFactory = contextFactory,
        executor = executor
    )

    /**
     * SSH/SFTP 远程文件系统（Operit 对标 §4.7 缺项）—— 与 GuestFilesystem 同层
     * 注入（terminal/fs 包），但作用域是**远端主机**而非本地 rootfs。
     * KnownHostsStore 单例由独立 @Provides 提供（app 侧 UI「信任此主机」时调用
     * [com.apex.agent.platform.TerminalFs.KnownHostsStore.remember] 持久化）。
     */
    @Provides
    @Singleton
    fun provideKnownHostsStore(): com.apex.agent.platform.TerminalFs.KnownHostsStore =
        com.apex.agent.platform.TerminalFs.InMemoryKnownHostsStore()

    @Provides
    @Singleton
    fun provideRemoteSshFilesystem(
        knownHosts: com.apex.agent.platform.TerminalFs.KnownHostsStore
    ): com.apex.agent.platform.TerminalFs.RemoteSshFilesystem =
        com.apex.agent.platform.TerminalFs.RemoteSshFilesystem(knownHosts = knownHosts)

    /**
     * T82: GuestBridgeService —— apexctl 桥宿主（guest 脚本 ↔ Android 能力）。
     * 桥根目录落在持久化 home bind 下（host `<filesDir>/linux/home/.apex/bridge`
     * = guest `/root/.apex/bridge`）—— 复用既有 bind，不引入新 bind 面。
     * Android 侧 handler 见 [com.apex.agent.bridge.AndroidBridgeHandlers]。
     * S09 起第 4 个 handler `device`（DCP 结构化设备操作）注入 [DeviceOpsPort]
     * —— guest 与 Agent 侧走同一执行面（同一 preflight / gate / 审计）。
     *
     * #854：剪贴板桥默认关闭 —— 门禁实时读设置（SettingsRepository 流，非
     * 构造期快照），LLM 工具与 guest 内任意进程共用同一道门（切开关即生效）。
     */
    @Provides
    @Singleton
    fun provideGuestBridgeService(
        @ApplicationContext context: Context,
        userHome: GuestUserHome,
        deviceOpsPort: com.apex.agent.core.tools.device.DeviceOpsPort,
        settingsRepository: com.apex.agent.ui.screen.settings.SettingsRepository
    ): GuestBridgeService = GuestBridgeService(
        bridgeRoot = java.io.File(userHome.hostDir(), ".apex/bridge"),
        handlers = com.apex.agent.bridge.AndroidBridgeHandlers.all(
            context = context,
            port = deviceOpsPort,
            clipboardBridgeEnabled = {
                settingsRepository.agentSettings.value.clipboardBridgeEnabled
            }
        ),
        scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default
        )
    )
}
