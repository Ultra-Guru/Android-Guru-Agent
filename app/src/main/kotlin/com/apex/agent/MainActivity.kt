package com.apex.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.apex.agent.service.ApexCoreService
import com.apex.agent.service.CoreServiceGate
import com.apex.agent.service.StartupWatchdog
import com.apex.agent.ui.ApexRoot
import com.apex.agent.ui.language.LanguageManager
import com.apex.agent.ui.screen.onboarding.OnboardingFlow
import com.apex.agent.ui.screen.onboarding.OnboardingScreen
import com.apex.agent.ui.screen.settings.SettingsRepository
import com.apex.agent.ui.theme.AccentPalette
import com.apex.agent.ui.theme.ApexTheme
import com.apex.agent.ui.theme.CustomBackgroundLayer
import com.apex.agent.ui.theme.LocalShowTimestamps
import com.apex.agent.ui.theme.UiStyle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var languageManager: LanguageManager

    /** P0-1（#223/TerminalRuntime 生命周期接线）：Activity 是运行时的前台宿主
     * ——isFinishing 且 Keep Alive 关闭时负责优雅收尾（详见 onDestroy）。 */
    @Inject
    lateinit var terminalRuntime: com.apex.agent.platform.terminal.runtime.TerminalRuntime

    // #779：通知点击直达路由的入队通道（handleNavRouteExtra）
    @Inject
    lateinit var navBridge: com.apex.agent.tools.AppNavigationBridge

    /** attachBaseContext 时静态读出的已应用语言（system/zh/en）；供语言变化 recreate 判定。 */
    private var appliedLanguage: String? = null

    override fun attachBaseContext(newBase: Context) {
        // 语言切换基建：attachBaseContext 早于 onCreate / Hilt 字段注入，不能用注入的
        // LanguageManager —— 用其 companion 静态快读 SharedPreferences（apex_settings
        // 的 agent_settings_v2 JSON 里 language 字段），再 createConfigurationContext
        // 包裹对应 Locale；system 则原样返回（交系统 locale）。
        val lang = LanguageManager.resolveLanguageFromPrefs(newBase)
        appliedLanguage = lang
        super.attachBaseContext(LanguageManager.applyLanguage(newBase, lang))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // ═══ #857：FLAG_SECURE 屏幕防护（默认开）═══
        // 终端输出 / 金库密钥页 / 聊天记录等敏感面此前会进入最近任务缩略图
        // 与系统截屏/录屏 —— 置位 FLAG_SECURE 后窗口内容对截屏管线不可见。
        // 代价：用户自己也截不了本应用的屏（需截取终端或聊天时在
        // 设置 → 权限页「屏幕安全」临时关闭，下方 collector 热切换、无需
        // 重启）。首帧前同步置位（防启动闪现），运行期切换由下方 collector
        // 跟随 AgentSettings.secureScreen（默认 true，旧配置升级即受保护）。
        applySecureScreen(settingsRepository.agentSettings.value.secureScreen)

        // ★ 修复（终端页「输入框挡住命令」的 API<30 档）：edge-to-edge（
        //   LAYOUT_FULLSCREEN|LAYOUT_HIDE_NAVIGATION）在 API 30 以下会令
        //   windowSoftInputMode=adjustResize **失效**，且 WindowInsets.ime() 恒报 0
        //   —— 键盘弹出时窗口不 resize、Compose 层也拿不到 IME 高度，键盘直接物理
        //   盖住终端底部与扩展键条。API 30+ 的 ime insets 逐帧动画通道不受影响，
        //   照常启用；API<30 回退经典 decor-fits 路径（窗口随键盘 resize，所有页面
        //   的底部输入区自动避让），ApexRoot 侧同步对该 API 档传零 contentWindowInsets
        //   （装饰层已物理避让系统栏，Compose 侧不再叠加边距避免双份）。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            enableEdgeToEdge()
        }
        // P1-3（6-c）：ApexCoreService 此前仅 BootReceiver（BOOT/MY_PACKAGE_REPLACED）拉起，
        // 全新安装直到重启前核心前台服务从未运行——BrowserOverlay/CyberNeonBall 的
        // WAITING_HUMAN 接管浮窗永远不注册。在前台 Activity 创建时幂等启动（服务已在跑
        // 时重复 startForegroundService 仅再次 onStartCommand，无害；前台 Activity 不受
        // Android 12+ 后台 FGS 启动限制；Manifest 已声明 FOREGROUND_SERVICE(_SPECIAL_USE)
        // + specialUse 类型 + PROPERTY_SPECIAL_USE_FGS_SUBTYPE，服务 onCreate 建 channel、
        // onStartCommand 立即 startForeground，满足 5s 前台化窗口）。
        // 二轮审计 A-6：companion 静态首启标记 —— 进程存活期只拉起一次，避免每次
        // 旋转重建都触发 onStartCommand 的系统噪音（通知/日志）。进程重启或服务被
        // 系统杀死后首次重建会再次拉起，语义不受影响。
        if (!CoreServiceGate.startedThisProcess) {
            CoreServiceGate.markStarted()
            ContextCompat.startForegroundService(this, Intent(this, ApexCoreService::class.java))
        }

        // ═══ v1.4.4 #4：电池优化白名单引导（一次性）═══
        // keepAlive 默认开（前台服务常驻语义）；厂商 ROM 的电池优化会在后台杀
        // 服务导致长任务中断。Manifest 已声明 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS，
        // 首启且未在白名单时发起系统豁免请求；用户拒绝过就不再骚扰（SP 记问）。
        //
        // Onboarding v2 门控：引导页第 3 页已含「忽略电池优化」步骤 ——
        // 引导未完成（新装 + 升级后首启重看）时压制本一次性弹窗，避免
        // 系统对话框叠在引导页上；完成引导但跳过该步骤的用户，由本
        // 兜底在下次冷启动补问一次。
        val s = settingsRepository.agentSettings.value
        if (s.onboardingCompleted && s.onboardingVersion >= OnboardingFlow.CURRENT_VERSION) {
            maybeRequestBatteryOptimizationExemption()
        }

        // #779：通知点击直达（冷启动路径——进程死亡后通知点击；后台存活路径
        // 走 onNewIntent）。extras 解析 → 导航桥入队，ApexRoot 组合后补导航。
        handleNavRouteExtra(intent)

        // ═══ v1.4.9：启动看门狗 —— 主路径连续崩溃自愈 ═══
        // 秒闪退锁死场景：onboardingCompleted 已落盘，主路径（ApexRoot 首帧 /
        // VM 构造 / init 协程 / 恢复扫描）任一环节确定性崩溃 → 每次冷启动直
        // 接走主路径再崩，用户被锁死。看门狗按「进程纪元 + 稳定窗口」计数连
        // 崩次数，达到阈值时在此回滚引导标记：本次启动回到 Onboarding（引导
        // 页不依赖主路径组件，本身稳定存活），彻底打破循环。梯度自愈详见
        // StartupWatchdog（连续 2 次：隔离 taskstore 恢复输入；3 次：回滚引导）。
        if (s.onboardingCompleted &&
            s.onboardingVersion >= OnboardingFlow.CURRENT_VERSION &&
            runCatching { StartupWatchdog.noteMainUiAttempt(this) }.getOrDefault(false)
        ) {
            runCatching {
                settingsRepository.updateAgentSettings {
                    copy(onboardingCompleted = false, onboardingVersion = 0)
                }
            }
            android.util.Log.w(
                "MainActivity",
                "watchdog: consecutive main-ui crashes detected — onboarding reset to break crash loop"
            )
        }

        // 语言切换：设置中心 language 与当前已应用语言不同 → recreate 重新走
        // attachBaseContext（新实例以新语言包裹，stringResource 即时取新资源）。
        // 首帧发射值 == attachBaseContext 读到的持久化值，不会误重建。
        lifecycleScope.launch {
            languageManager.language.collect { lang ->
                if (lang != appliedLanguage) {
                    appliedLanguage = lang
                    recreate()
                }
            }
        }

        // #857：屏幕安全开关的运行期热切换（设置 → 权限页「屏幕安全」）——
        // StateFlow 首个发射值与 onCreate 已置位值相同，collect 只在用户切换
        // 后产生实际增删 flag 动作（其余设置项变更重复置位幂等、零成本）。
        lifecycleScope.launch {
            settingsRepository.agentSettings.collect { cfg -> applySecureScreen(cfg.secureScreen) }
        }
        setContent {
            // #840：首帧全量绘制上报（TTFD）—— 配合 app/src/main/baseline-prof.txt
            // 与 ProfileInstaller：冷启动「进程创建 → 界面完整绘制」从此可测
            // （macrobenchmark / Play Vitals 的采样点）。withFrameNanos 等首帧
            // 实际提交后再上报，避免「还没画就报 drawn」；进程存活期重复调用
            // 仅追加日志，无害。
            LaunchedEffect(Unit) {
                withFrameNanos { }
                reportFullyDrawn()
            }
            // 全局外观由设置中心驱动：主题模式 / 动态取色 / 字体缩放 / 时间戳开关
            val settings by remember { settingsRepository.agentSettings }.collectAsStateWithLifecycle()
            val darkTheme = when (settings.themeMode) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            ApexTheme(
                darkTheme = darkTheme,
                dynamicColor = settings.dynamicColor,
                accentPalette = AccentPalette.fromKey(settings.accentPalette),
                uiStyle = UiStyle.fromKey(settings.uiStyle)
            ) {
                // 全局字体缩放：在系统 fontScale 基础上叠加设置中心的缩放系数
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(
                        density = density.density,
                        fontScale = density.fontScale * settings.fontScale
                    ),
                    LocalShowTimestamps provides settings.showTimestamps
                ) {
                    // 自定义背景层：垫在全部内容之下
                    Box(modifier = Modifier.fillMaxSize()) {
                        // 底层：自定义背景或纯色 fallback
                        if (settings.backgroundImageUri.isNotBlank()) {
                            CustomBackgroundLayer(
                                uri = settings.backgroundImageUri,
                                darkTheme = darkTheme,
                                dim = settings.backgroundDim
                            )
                        } else {
                            Box(
                                Modifier.fillMaxSize()
                                    .background(MaterialTheme.colorScheme.background)
                            )
                        }

                        // 内容层：透明 Surface，让背景层透出
                        Surface(
                            modifier = Modifier.fillMaxSize(),
                            color = Color.Transparent
                        ) {
                            // 新手引导：首次启动（或升级到新引导版本后的首启）先走
                            // 五页 Onboarding；完成标记持久化在 AgentSettings
                            // （onboardingCompleted + onboardingVersion 双字段 ——
                            // 版本低于当前引导版的老用户重看一次，新权限步骤与
                            // 工作区选择借引导页布道，与 v1 重看语义一致）。
                            if (settings.onboardingCompleted &&
                                settings.onboardingVersion >= OnboardingFlow.CURRENT_VERSION
                            ) {
                                ApexRoot()
                            } else {
                                OnboardingScreen(
                                    workspaceScope = settings.workspaceScope,
                                    workspaceFolderName = settings.workspaceFolderName,
                                    onWorkspaceSelected = { scope, folderUri, folderName ->
                                        settingsRepository.updateAgentSettings {
                                            copy(
                                                workspaceScope = scope,
                                                workspaceFolderUri = folderUri,
                                                workspaceFolderName = folderName
                                            )
                                        }
                                    },
                                    onFinished = {
                                        settingsRepository.updateAgentSettings {
                                            copy(
                                                onboardingCompleted = true,
                                                onboardingVersion = OnboardingFlow.CURRENT_VERSION
                                            )
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        // ═══ P0-1（#223）：TerminalRuntime 生命周期接线 ═══
        // TerminalRuntime.shutdown()（cancel 全部 job → close 全部 session →
        // nativeCloseAll 兜底 → 停 pump/协程域）此前在生产代码零调用 —— 用户
        // 退出 app 后 fd/Job 只能等进程死亡由内核回收，会话元数据依赖 2s
        // autosave 兜底（#223「崩溃恢复是空操作」的直接根因）。
        // 分工：Keep Alive **关**时本 Activity 是运行时宿主 —— isFinishing 即
        // 收尾；Keep Alive **开**时交由 ApexCoreService.onDestroy（服务在
        // 后台被停时收尾）—— 避免双重宿主语义打架。
        if (isFinishing && !CoreServiceGate.keepAliveEnabled(this)) {
            CoreServiceGate.markStopped()
            runCatching { stopService(Intent(this, ApexCoreService::class.java)) }
            gracefulShutdownTerminalRuntime()
        }
        super.onDestroy()
    }

    /**
     * #857：按开关同步 FLAG_SECURE —— true 置位（内容不进缩略图/截屏/录屏），
     * false 显式清除（恢复用户截屏能力）；setFlags/clearFlags 均幂等，
     * 重复调用零成本。仅在主线程被调用（onCreate 与 lifecycleScope 默认
     * Main 调度器）。
     */
    private fun applySecureScreen(enabled: Boolean) {
        if (enabled) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    /** 优雅收尾终端运行时：独立作用域 + 10s 有界等待（幂等 —— runtime 内部
     * shutdownGate 保证重复调用直接返回首次结果）。失败仅记日志：收尾是
     * 增益路径，不允许炸 UI 生命周期。 */
    private fun gracefulShutdownTerminalRuntime() {
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
        ).launch {
            runCatching {
                kotlinx.coroutines.withTimeout(10_000L) { terminalRuntime.shutdown() }
            }.onSuccess { result ->
                result.getOrNull()?.let {
                    android.util.Log.i(
                        "MainActivity",
                        "terminal runtime shutdown: sessionsClosed=${it.sessionsClosed}, " +
                            "jobsCancelled=${it.jobsCancelled}, clean=${it.clean}"
                    )
                }
            }.onFailure {
                android.util.Log.w("MainActivity", "terminal runtime shutdown failed: ${it.message}")
            }
        }
    }

    /**
     * v1.4.4 #4：电池优化豁免引导 —— 仅首启一次（用户拒绝即不再问）。
     * 全链路 runCatching：引导是增益路径，任何 ROM 差异都不阻断启动。
     */
    private fun maybeRequestBatteryOptimizationExemption() {
        runCatching {
            val prefs = getSharedPreferences(BATTERY_ASK_PREFS, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_ASKED, false)) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                prefs.edit().putBoolean(KEY_ASKED, true).apply()
                return
            }
            prefs.edit().putBoolean(KEY_ASKED, true).apply()
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    companion object {
        /** v1.4.4 #4：电池优化引导一次性标记（拒绝过不再问）。 */
        private const val BATTERY_ASK_PREFS = "apex_one_shot_flags"
        private const val KEY_ASKED = "battery_optim_asked"

        /**
         * #779：通知点击直达路由 extras 键（ApexNotifications 填入）。
         * 值为 DrawerDestination.route 白名单串（如 "code"）。
         */
        const val EXTRA_NAV_ROUTE = "com.apex.agent.extra.NAV_ROUTE"
    }

    /**
     * #779：通知路由 extras 解析 → 导航桥入队。
     *
     * 两路汇合：冷启动（onCreate 后 intent）与后台存活（singleTop →
     * onNewIntent）。经 AppNavigationBridge 入队（与 AppScreenOpen 工具
     * 同一条通道）：StateFlow 持留最新未消费请求，ApexRoot 恢复组合即补导航；
     * requestOpen 自带 KNOWN_ROUTES 白名单（未知路由拒绝，无任意路由注入）。
     */
    private fun handleNavRouteExtra(intent: Intent?) {
        val route = intent?.getStringExtra(EXTRA_NAV_ROUTE) ?: return
        navBridge.requestOpen(route)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTop 已存在实例时通知点击走此路（任务栈顶直达，无重建）
        handleNavRouteExtra(intent)
    }
}
