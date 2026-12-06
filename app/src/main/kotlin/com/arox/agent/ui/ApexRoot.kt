package com.arox.agent.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.annotation.StringRes
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.arox.agent.BuildConfig
import com.arox.agent.R
import com.arox.agent.changelog.ChangelogStartupHost
import com.arox.agent.ui.component.FeedbackHost
import com.arox.agent.ui.component.OfflineBanner
import com.arox.agent.ui.component.UpdateBanner
import com.arox.agent.ui.component.rememberImeDismisser
import com.arox.agent.ui.drawer.ApexDrawerContent
import com.arox.agent.ui.drawer.ApexNavigationRail
import com.arox.agent.ui.drawer.RAIL_MIN_WIDTH_DP
import com.arox.agent.ui.glass.GlassIconButton
import com.arox.agent.ui.screen.about.AboutScreen
import com.arox.agent.ui.screen.browser.BrowserScreen
import com.arox.agent.ui.screen.code.CodeScreen
import com.arox.agent.ui.screen.diagnostics.DiagnosticsScreen
import com.arox.agent.ui.screen.glass.GlassLabScreen
import com.arox.agent.ui.screen.log.LogViewerScreen
import com.arox.agent.ui.screen.hubcenter.AggregationCenterScreen
import com.arox.agent.ui.screen.permissions.PermissionsScreen
import com.arox.agent.ui.screen.playground.PlaygroundScreen
import com.arox.agent.ui.screen.settings.SettingsScreen
import com.arox.agent.ui.screen.memory.MemoryScreen
import com.arox.agent.ui.screen.storage.StorageScreen
import com.arox.agent.ui.screen.terminal.UbuntuEnvironmentScreen
import com.arox.agent.ui.screen.templates.TemplateStudioScreen
import com.arox.agent.ui.screen.usage.UsageDashboardScreen
import com.arox.agent.ui.screen.vault.VaultScreen
import com.arox.agent.update.UpdateCenter
import com.arox.agent.service.StartupWatchdog
import com.arox.agent.ui.screen.code.WorkspaceBrowserHost
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * 抽屉导航目标
 *
 * labelRes：目的地名称的字符串资源（i18n，经 stringResource 取词；
 * 原硬编码中文 label 已迁移 values[-zh]/strings_core.xml 的 drawer_* key）。
 */
sealed class DrawerDestination(
    val route: String,
    @StringRes val labelRes: Int,
    val icon: ImageVector
) {
    // Coding 模式：本软件的唯一核心工作面（独立引擎实例 + 工作区 + code_* 工具集）。
    data object Code : DrawerDestination("code", R.string.drawer_code, Icons.Default.Code)
    // #197 模板工坊：Agent/Coding 双层模板 + Agent 角色详细设置的独立页面入口。
    data object Templates : DrawerDestination("templates", R.string.drawer_templates, Icons.AutoMirrored.Filled.ListAlt)
    // T97 Ubuntu 大重构：控制台 UI 退役（Ubuntu 归 Agent 全权掌控），本目的地
    // 改指 Ubuntu 开发环境安装页（rootfs 生命周期 + 版本自选依赖安装）。
    // route 保留 "terminal" —— NavigationBackStack 的 Saver 往返零迁移成本。
    data object UbuntuEnv : DrawerDestination("terminal", R.string.drawer_ubuntu_env, Icons.Default.Terminal)
    // Skill 屏已移除 —— 技能的安装/启停统一由「市场 · Skills」页承担，
    // 抽屉里再放一个只读列表是重复入口（两者数据源同一份 SkillRegistry）。
    // 工具聚合中心（原「市场」顶层整体退役）：route 保留 "market" ——
    // NavigationBackStack 的 Saver 往返与老 "skill" 兜底路由零迁移成本。
    data object HubCenter : DrawerDestination("market", R.string.drawer_market, Icons.Default.Hub)
    // 浏览器大功能（v1.5.0 内置化）：会话状态/标签/最近动作驾驶舱 + 人工接管入口。
    // Language 图标即地球，与浏览器语义天然契合。
    data object Browser : DrawerDestination("browser", R.string.drawer_browser, Icons.Default.Language)
    data object Memory : DrawerDestination("memory", R.string.drawer_memory, Icons.Default.Storage)
    // 存储与数据管理（附件/rootfs 占用/会话历史导出清空 —— 均为真实数据源）
    data object Storage : DrawerDestination("storage", R.string.drawer_storage, Icons.Default.FolderOpen)
    data object Permissions : DrawerDestination("permissions", R.string.drawer_permissions, Icons.Default.Security)
    // #167 加密剪切板金库：人工储放 GitHub token / AI 密钥，Agent 只见标签不见明文
    data object Vault : DrawerDestination("vault", R.string.drawer_vault, Icons.Default.Lock)
    data object Log : DrawerDestination("log", R.string.drawer_log, Icons.Filled.Info)
    data object Settings : DrawerDestination("settings", R.string.drawer_settings, Icons.Default.Settings)
    // 游乐场（玻璃实验室正上方）：插件化街机 —— 十款 pretext HTML 游戏插件
    // （assets 内置 + filesDir 可导入）+ 原生《字符风暴 GLYPH STORM》孪生。
    data object Playground : DrawerDestination("playground", R.string.drawer_playground, Icons.Default.SportsEsports)
    // 玻璃实验室 —— 内部 Liquid Glass 验收页（Spec §20：背景变化/网格/高对比文字/移动元素）
    data object GlassLab : DrawerDestination("glasslab", R.string.drawer_glasslab, Icons.Default.BlurOn)
    // v1.4.4 #6：用量仪表盘 —— 按天/按模型/按会话的 token 消耗分解（持久化账本）
    data object Usage : DrawerDestination("usage", R.string.drawer_usage, Icons.Default.DataUsage)
    // v1.4.4 #7：诊断中心 —— 应用/设备信息 + 崩溃记录 + 日志文件 + 一键诊断包
    data object Diagnostics : DrawerDestination("diagnostics", R.string.drawer_diagnostics, Icons.Default.BugReport)
    // v1.6 Coding 工作区浏览器（apex-kit-workspace）：Coding 屏右上角文件图标
    // 压栈进入；不进抽屉列表 —— 编码场景专属页（文件夹/Git/变更和产物 + 实时跟随）。
    data object WorkspaceBrowser : DrawerDestination("workspace-browser", R.string.drawer_workspace_browser, Icons.Outlined.FolderOpen)
    // 关于页 —— 固定在抽屉最下方的独立入口（v1.4.3：从设置页「关于」区升级为一级页面；
    // 图标用 Outlined 与 Log 页的 Filled.Info 区分）
    data object About : DrawerDestination("about", R.string.drawer_about, Icons.Outlined.Info)
}

// #224：导航状态与 route 映射已抽至 NavigationBackStack.kt（含
// rememberSaveable Saver 与 destinationFromRoute 容错映射）——
// 单值 currentDestination 无法表达「来源页」，返回栈需要 current +
// history 两份持久化状态，独立成文件保持 ApexRoot 精简。

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApexRoot() {
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    // #224：真实导航返回栈 —— current + history 一并 rememberSaveable
    // （route 列表经 Saver 往返，旋转/进程重建不丢）。取代 P2-5 的单值
    // currentDestination：单值无法表达「来源页」，返回被硬编码回 Agent。
    // 语义：抽屉一级导航 = 替换（清栈）；应用内前进（去配置/看更新）= 压栈；
    // 返回 = 弹栈，栈空兜底回 Agent。详见 NavigationBackStack.kt。
    val navStack = rememberNavigationBackStack()
    val currentDestination = navStack.current
    // #224（症状②）：按 route 隔离各目的地 rememberSaveable 状态 ——
    // 切页时旧屏不再随 when 分支整体离开组合而丢失滚动位置/展开态。
    val destinationStateHolder = rememberSaveableStateHolder()

    // 全局状态数据源（AppStatusViewModel）：网络状态 / 设置快照 /
    // GitHub token —— Agent 聊天屏移除后由独立轻量 VM 承载。
    val appVm: AppStatusViewModel = hiltViewModel()

    // ═══ IME 收回纪律（2026-10 用户反馈三连修）═══
    // ① 点消息区空白 → 收起：AgentChatScreen / CodeStreamTimeline 的
    //    imeDismissOnTap（消息列表层，见各屏）；
    // ② 打开抽屉（汉堡钮 / 边缘滑动）→ 收起：下方 snapshotFlow 监听
    //    drawerState.targetValue 变 Open，两条打开路径全覆盖；
    // ③ 切换页面 → 收起：目的地变化统一收起（抽屉选中 / 返回键弹栈 /
    //    页内压栈全路径）；旧实现依赖焦点 View 移出组合的系统隐式行为，
    //    edge-to-edge + AndroidView EditText 场景实测不收。
    val imeDismisser = rememberImeDismisser()

    // ②：抽屉目标态变 Open 即收（手势拖过阈值同样触发 targetValue 翻转）
    LaunchedEffect(drawerState) {
        snapshotFlow { drawerState.targetValue }
            .distinctUntilChanged()
            .collect { target -> if (target == DrawerValue.Open) imeDismisser.dismiss() }
    }

    // ③：目的地切换统一收起（首次组合也会触发一次 —— 无键盘时是 no-op）
    LaunchedEffect(currentDestination) {
        imeDismisser.dismiss()
    }

    // ═══ App Control：工具 → UI 的真实导航桥 ═══
    // AppScreenOpen 工具（「帮我打开设置」）经 AppNavigationBridge 入队请求；
    // 此处收集并执行真实压栈导航 —— Agent 的承诺在用户眼前兑现，而非提示词
    // 模拟。StateFlow 持留最新未消费请求：UI 暂时不可达（后台执行）时也不丢，
    // 恢复组合即补导航；消费即清空防重复。
    val navBridgeVm: AppNavBridgeViewModel = hiltViewModel()
    LaunchedEffect(Unit) {
        navBridgeVm.bridge.requests.collect { req ->
            if (req != null) {
                destinationFromRoute(req.route).let { navStack.push(it) }
                navBridgeVm.bridge.consume()
            }
        }
    }

    // ═══ v1.4.4 #6：全局网络状态 —— 离线横幅（所有页面顶部）═══
    val isOnline by appVm.networkMonitor.isOnline.collectAsStateWithLifecycle()

    // ═══ v1.4.5：新版本浮窗（非强制）—— App 启动静默检查发现新版时顶部提醒 ═══
    val updateBanner by UpdateCenter.bannerVisible.collectAsStateWithLifecycle()

    // ═══ v1.4.5：启动即检查更新（UpdateCenter 内部 6h 节流；进程重建不重复拉）═══
    // v1.4.9 闪退防御：整体 runCatching —— requireContext 在中枢未就绪时
    // error() 抛 ISE，裸 LaunchedEffect 协程异常同样杀死进程。
    // 自动更新补丁总开关（关于页面板顶部）：默认关 —— 关闭后启动零检查
    // 零浮窗零下载；开启后命中新版自动在后台下载增量补丁（autoDownloadPatch）。
    LaunchedEffect(Unit) {
        runCatching {
            if (appVm.settingsRepository.agentSettings.value.autoUpdateCheck) {
                UpdateCenter.checkForUpdate(
                    currentVersionCode = BuildConfig.VERSION_CODE,
                    force = false,
                    fromTrigger = "app-start",
                    autoDownloadPatch = true
                )
            }
        }.onFailure {
            android.util.Log.w("ApexRoot", "startup update check failed: ${it.message}")
        }
    }

    // ═══ v1.4.9：启动看门狗稳定窗口 —— 主 UI 存活 20s 即宣告稳定 ═══
    // ApexRoot 首次组合存活至此，说明首帧/VM 构造/init 协程均已扛过最危险
    // 窗口；清零看门狗连续崩溃计数（此后崩溃属普通崩溃，不再触发自愈梯度）。
    val watchdogContext = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {
        delay(StartupWatchdog.STABLE_MS)
        runCatching { StartupWatchdog.noteMainUiStable(watchdogContext) }
    }

    // ═══ UX-2 / #224：系统返回键导航链 ═══
    // 先沿 #224 历史栈回退（聊天页「去配置」→设置→改完返回 = 回聊天上下文，
    // 不再被强制拽回 Agent）；栈空（抽屉直入的一级页）保持 UX-2 既有行为：
    // 回 Agent 聊天主页。Agent 页不拦截（交系统默认行为）。
    // 注意组合顺序：BackHandler 后组合者先消费（LIFO）——抽屉关闭器放在
    // 目标回退之后组合，保证抽屉打开时优先只关抽屉，不再连带跳页。
    val navigateBack: () -> Unit = {
        if (!navStack.pop()) navStack.navigateToTopLevel(DrawerDestination.Code)
    }
    BackHandler(enabled = currentDestination != DrawerDestination.Code) {
        navigateBack()
    }
    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }

    // ═══ v1.4.4 #6：统一反馈层 —— 全树提供 LocalFeedbackController ═══
    // 包在最外层：任何页面的 Toast/Snackbar 反馈都走统一视觉（严重级配色 +
    // SnackbarHost 底部弹出）。子树未消费无副作用；Noop 默认保证预览可用。
    FeedbackHost {
    // ★ 抽屉手势收敛（用户反馈：右滑误触拉出抽屉太频繁，只保留左上角
    // 三条杠入口）：M3 ModalNavigationDrawer 的边缘滑动开抽屉整体关闭
    // （gesturesEnabled=false）。终端页的横向手势抢消费问题随之根治。
    //
    // ★★ scrim 点击收回自建（M3 1.4.0 回归）：ModalNavigationDrawer 的 scrim
    // 点击关闭回调内部被 `gesturesEnabled && confirmStateChange(...)` 门控 ——
    // 本 app 为防误触必须 gesturesEnabled=false，scrim 点击因此失效（旧注释
    // 「scrim 点击关闭不经过 gesturesEnabled」基于早期 M3 行为，1.4.0 已不成立）。
    // 自建点击捕获层：抽屉打开时常驻覆盖「抽屉页之外的空白区」，点击即关；
    // 层级在 M3 scrim 之上（后组合先命中），消费 tap 后 M3 自身的空转 scrim
    // 手势自然取消 —— 互不干扰。返回键关抽屉（BackHandler）与选中条目收起
    // 通道不变。
    Box(modifier = Modifier.fillMaxSize()) {
    // UI-1：抽屉与宽屏导航栏共用同一份选中回调 —— 切页前先收输入法（不等目的地
    // 重组，立即执行）；#224：抽屉一级导航 = 替换语义（清空历史栈 —— 顶层切换不
    // 产生返回层级，标准 drawer/bottom-nav 惯例）。
    val onDestinationSelected: (DrawerDestination) -> Unit = { dest ->
        imeDismisser.dismiss()
        navStack.navigateToTopLevel(dest)
        scope.launch { drawerState.close() }
    }
    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = false,
        drawerContent = {
            ApexDrawerContent(
                currentDestination = currentDestination,
                // 抽屉收起时由内容侧自清筛选与焦点（见 ApexDrawerContent 头注）
                drawerState = drawerState,
                onDestinationSelected = onDestinationSelected
            )
        }
    ) {
        // UI-1：自适应导航 —— 窗口宽度 ≥840dp（M3 expanded 档）时内容区左侧常驻
        // NavigationRail（汉堡钮仍打开完整抽屉）；窄屏 Row 内只有 Scaffold，布局与
        // 改造前一致。导航语义零变化：两处入口共用上面的回调与当前目的地。
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val railVisible = maxWidth >= RAIL_MIN_WIDTH_DP.dp
            Row(modifier = Modifier.fillMaxSize()) {
                if (railVisible) {
                    ApexNavigationRail(
                        currentDestination = currentDestination,
                        onDestinationSelected = onDestinationSelected,
                        onOpenDrawer = {
                            // 与顶栏汉堡钮同款纪律：开抽屉前先收输入法
                            imeDismisser.dismiss()
                            scope.launch { drawerState.open() }
                        }
                    )
                }
                Scaffold(
                    // 修复：edge-to-edge 后 adjustResize 失效，键盘弹出会直接盖住输入栏 ——
                    // 将 IME insets 并入内容内边距，键盘弹出时整个内容区（含底部输入栏）上移。
                    contentWindowInsets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        // ★ 修复（终端页「输入框挡住命令」的 API<30 档配套）：API 30+ 沿用
                        //   edge-to-edge 的 ime insets 动画通道；API<30 走经典 decor-fits
                        //   （MainActivity 同步开关），装饰层已物理避让系统栏且窗口随键盘
                        //   resize —— 这里传零 insets，避免 Compose 侧再加一份系统栏边距。
                        WindowInsets.systemBars.union(WindowInsets.ime)
                    } else {
                        WindowInsets(0, 0, 0, 0)
                    },
                    topBar = {
                        // 终端屏自带二级顶栏（含终端抽屉入口）——若此处再渲染根顶栏，会出现双顶栏双汉堡
                        // 工作区浏览器页自带头部（胶囊标签栏 + 叉号），与终端页同款排除
                        if (currentDestination != DrawerDestination.UbuntuEnv &&
                            currentDestination != DrawerDestination.WorkspaceBrowser
                        ) {
                            TopAppBar(
                            title = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Surface(
                                        shape = CircleShape,
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                currentDestination.icon,
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp),
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                    Text(
                                        text = stringResource(currentDestination.labelRes),
                                        style = MaterialTheme.typography.titleLarge
                                    )
                                }
                            },
                            navigationIcon = {
                                // 顶栏菜单钮 → GlassIconButton —— Frosted 档：
                                // 顶栏无内容可采样，诚实降级为主题薄霜 + 边缘光 + 高光
                                GlassIconButton(
                                    icon = Icons.Default.Menu,
                                    contentDescription = stringResource(R.string.drawer_open_nav),
                                    onClick = {
                                        // 开抽屉前先收输入法（snapshotFlow 兜底边缘滑动路径）
                                        imeDismisser.dismiss()
                                        scope.launch { drawerState.open() }
                                    },
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                titleContentColor = MaterialTheme.colorScheme.onSurface,
                                navigationIconContentColor = MaterialTheme.colorScheme.primary
                            )
                        )
                        }
                    }
                ) { padding ->
                    // P2-4（6-c）：Scaffold 已用 contentWindowInsets = systemBars.union(ime)
                    // 把 IME insets 并入内容内边距，此处再 .imePadding() 会双重叠加（键盘弹出
                    // 时输入栏被抬得过高）。去掉冗余 .imePadding()，保留 contentWindowInsets 路径。
                    Column(modifier = Modifier.padding(padding)) {
                        // ═══ v1.4.4 #6：离线横幅（断网即现，恢复即隐；不影响任何页面布局）═══
                        OfflineBanner(isOnline = isOnline)

                        // ═══ v1.4.5：新版本浮窗（非强制 —— 检测到新版且未忽略时顶部提醒）═══
                        UpdateBanner(
                            visible = updateBanner,
                            // #224：压栈语义 —— 「查看」进关于页后按返回回原页
                            onOpenAbout = { navStack.push(DrawerDestination.About) }
                        )

                        // ═══ 更新日志弹窗（changelog 通道 v1）═══
                        // 升级/热更后首启弹「本次更新内容」（每版一次，「知道了」落已读）；
                        // 远端领先且自动检查开启时弹「发现新版本」（日志 + 前往下载）。
                        // 「前往下载」= 应用内压栈进关于页（补丁就在那里下载/安装，
                        // 用户要求：不再跳 GitHub 发布页；浮窗「查看」同款语义）。
                        // 离线/异常静默降级，绝不阻塞启动；详见 com.arox.agent.changelog 包。
                        ChangelogStartupHost(
                            autoUpdateCheck = appVm.settingsRepository.agentSettings.value.autoUpdateCheck,
                            onGoToUpdate = { navStack.push(DrawerDestination.About) }
                        )

                        // ═══ 顶部上下文仪表盘长条（全局）—— v1.4.11 整体移除 ═══
                        // 用户反馈：顶部堆叠（TopAppBar + 本条 + 模式栏）把内容区压得
                        // 过低；本条为辅助诊断入口非高频操作，删除后页面上抬一档。
                        // token 用量数据仍可在「用量仪表盘」（Usage）页查看。

                        Box(modifier = Modifier.fillMaxSize()) {
                            // #224（症状②）：SaveableStateProvider 以 route 为 key 隔离并
                            // 保留各目的地 rememberSaveable 状态（滚动位置/展开态）——
                            // 切页不再随 when 分支整体离开组合而蒸发，返回来源页原样恢复。
                            destinationStateHolder.SaveableStateProvider(currentDestination.route) {
                                when (currentDestination) {
                                    DrawerDestination.Code -> CodeScreen(
                                        viewModel = hiltViewModel(),
                                        // 「小大脑」菜单 → 配置模型：跳设置页（压栈语义，
                                        // 改完返回 Coding 上下文 —— 与 Agent 屏同款）
                                        onOpenSettings = { navStack.push(DrawerDestination.Settings) },
                                        // v1.6 工作区浏览器：右上角文件图标压栈进入
                                        onOpenWorkspaceBrowser = { navStack.push(DrawerDestination.WorkspaceBrowser) }
                                    )
                                    DrawerDestination.WorkspaceBrowser -> WorkspaceBrowserHost(
                                        viewModel = hiltViewModel(),
                                        // 页内叉号 = 统一返回链（弹栈回 Coding，栈空兜底 Agent）
                                        onClose = navigateBack
                                    )
                                    DrawerDestination.Templates -> TemplateStudioScreen()
                                    DrawerDestination.UbuntuEnv -> UbuntuEnvironmentScreen(
                                        // 环境页不再有汉堡/边缘滑动拉抽屉 —— 返回钮走统一
                                        // 返回链（弹历史栈；栈空兑底回 Agent 主页，抽屉在那里可达）
                                        onBack = navigateBack
                                    )
                                    DrawerDestination.HubCenter -> AggregationCenterScreen()
                                    DrawerDestination.Browser -> BrowserScreen()
                                    DrawerDestination.Memory -> MemoryScreen()
                                    DrawerDestination.Storage -> StorageScreen()
                                    DrawerDestination.Permissions -> PermissionsScreen()
                                    DrawerDestination.Vault -> VaultScreen()
                                    DrawerDestination.Log -> LogViewerScreen()
                                    DrawerDestination.Usage -> UsageDashboardScreen()
                                    DrawerDestination.Diagnostics -> DiagnosticsScreen()
                                    DrawerDestination.Settings -> SettingsScreen(
                                        // P2-6（6-c）：最小修复双顶栏返回链——SettingsScreen 自带
                                        // TopAppBar 的返回键原为空操作（默认 onBack={}）。
                                        // #224：顶栏返回与系统返回统一语义 —— 先弹历史栈回
                                        // 来源页（如聊天页），栈空兜底回 Agent。
                                        onBack = navigateBack
                                    )
                                    DrawerDestination.Playground -> PlaygroundScreen()
                                    DrawerDestination.GlassLab -> GlassLabScreen()
                                    DrawerDestination.About -> AboutScreen(
                                        // Onboarding v3：关于页「重新查看新手引导」—— 回滚完成
                                        // 标记后 MainActivity 门控监听同一 StateFlow，随即切回引导页
                                        onReplayOnboarding = appVm::replayOnboarding
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ═══ scrim 点击收回捕获层（仅抽屉打开期间组合；M3 1.4.0 门控回归的自建兜底）═══
    // targetValue 立即翻转（open() 调用即 Open）—— 打开动画进行中点击也能关；
    // 关闭动画开始即移除，不拦截 M3 自身的收起过渡。点击同时收起输入法
    //（与选中条目收起同款纪律）。
    if (drawerState.targetValue == DrawerValue.Open) {
        DrawerScrimTapCatcher(
            onDismiss = {
                imeDismisser.dismiss()
                scope.launch { drawerState.close() }
            }
        )
    }
    }
    }
}

/**
 * ★★ scrim 点击收回捕获层：覆盖「抽屉页之外的空白区」，点击即关。
 *
 * 定位：宽 = 屏宽 - 抽屉页宽（288dp），对齐 End —— M3 抽屉页恒在 Start
 * 侧，LTR/RTL 下语义一致。无视觉（透明 + 无涟漪）：变暗视觉由 M3 scrim
 * 在下层照常渲染，本层只接管点击。层级在 M3 scrim 之上（后组合先命中），
 * 消费 tap 后 M3 自身的空转 scrim 手势自然取消，互不干扰。
 */
@Composable
private fun DrawerScrimTapCatcher(
    onDismiss: () -> Unit,
    sheetWidth: Dp = 288.dp
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val catcherWidth = (maxWidth - sheetWidth).coerceAtLeast(0.dp)
        if (catcherWidth > 0.dp) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(catcherWidth)
                    .fillMaxHeight()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss
                    )
            )
        }
    }
}
