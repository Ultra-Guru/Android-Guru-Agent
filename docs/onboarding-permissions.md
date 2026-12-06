# Onboarding v2 — 权限全量引导 × 工作区选择

> 分支 `feat/onboarding-permissions`。新手引导从「四页 + 仅通知权限」升级为
> 「五页 + 八步权限引导 + 工作区选择」：首次下载/安装的用户在引导页即可
> 按需完成全部关键授权（每一步都可跳过），并把 Agent 的文件操作范围收敛
> 到指定文件夹（默认操控所有）。所有权限的判态/跳转实现逐项核对过
> developer.android.com 官方文档（依据矩阵见 §2）。
>
> v3（2026-12）：引导重做为 Material 3 体验（品牌过渡页 + 入场动效 + 进度条 +
> M3 列表行，版本 2 → 3），见 §7。

## 0. 一句话结论

引导第 3 页 = 一张可滚动的八步授权卡片列表（存储 / 所有文件访问 / 修改
系统设置 / 安装未知来源 / 忽略电池优化 / 悬浮窗 / 通知 / 无障碍进阶），
第 4 页 = 工作区范围二选一（操控所有【默认】 vs SAF 选定文件夹），
全部步骤零门控可跳过；完成标记版本化（`onboardingVersion`），升级用户
重看一次以获知新能力。

## 1. 页面结构（v1 → v2）

| 页 | v1（四页） | v2（五页） |
|----|-----------|-----------|
| 1 | 欢迎（Viro 吉祥物） | 不变 |
| 2 | 核心能力三卡 | 不变 |
| 3 | 权限：仅通知运行时权限一卡 | **八步授权列表**（OnboardingPermissionsPage） |
| 4 | 就绪（模型配置提示） | **工作区选择**（OnboardingWorkspacePage，引导序号 8） |
| 5 | — | 就绪（新增工作区选择摘要回显） |

交互约定（对齐官方 requesting-permissions 的「不阻断用户」原则）：

- 顶栏「跳过」仍直达收束页；底部「下一步」永不因未授权而禁用；
- 每张权限卡：未授权「去授权」→ 授权后自动回填「✓ 已授权」并停用按钮；
- 当前系统版本不适用的步骤显示「无需」且不计入顶部进度分母
  （如 API 33+ 的传统存储权限、API 30 以下的所有文件访问）；
- 从系统设置页返回（ON_RESUME）自动重检 —— 与抽屉权限页
  PermissionsScreen 的双重刷新模式同源。

## 2. 八步权限的官方依据矩阵

实现前逐项抓取核对了 developer.android.com 对应页面（KDoc 里也留了摘要）。

| # | 步骤 | 判态 API | 授权入口 | 官方文档 |
|---|------|---------|---------|---------|
| 1 | 存储（READ/WRITE_EXTERNAL_STORAGE，API < 33） | `Context.checkSelfPermission` | 运行时弹窗（RequestMultiplePermissions） | training/permissions/requesting |
| 2 | 所有文件访问（MANAGE_EXTERNAL_STORAGE，API 30+） | `Environment.isExternalStorageManager()` | `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` + package Uri | training/data-storage/manage-all-files |
| 3 | 修改系统设置（WRITE_SETTINGS） | `Settings.System.canWrite()` | `ACTION_MANAGE_WRITE_SETTINGS` + package Uri | reference/android/provider/Settings |
| 4 | 安装未知来源（REQUEST_INSTALL_PACKAGES，API 26+） | `PackageManager.canRequestPackageInstalls()` | `ACTION_MANAGE_UNKNOWN_APP_SOURCES` + package Uri | reference（Android 8+ 按应用授权） |
| 5 | 忽略电池优化 | `PowerManager.isIgnoringBatteryOptimizations()` | `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` + package Uri | training/monitoring-device-state/doze-standby |
| 6 | 悬浮窗（SYSTEM_ALERT_WINDOW） | `Settings.canDrawOverlays()` | API 30+ 字面值 `android.settings.action.MANAGE_APP_OVERLAY_SETTINGS` + package Uri；以下 `ACTION_MANAGE_OVERLAY_PERMISSION` | reference/android/provider/Settings |
| 7 | 通知（POST_NOTIFICATIONS） | `NotificationManagerCompat.areNotificationsEnabled()` | API 33+ 运行时弹窗，否则 `ACTION_APP_NOTIFICATION_SETTINGS` | develop/ui/views/notifications/notification-permission |
| 进阶 | 无障碍（不占序号，可选） | AccessibilityManager 遍历已启用服务 | `ACTION_ACCESSIBILITY_SETTINGS` | 与抽屉权限页同款 |
| 8 | 工作区（独立成页） | 用户选择（无系统权限） | `ACTION_OPEN_DOCUMENT_TREE`（SAF） | guide/topics/providers/document-provider |

关键取舍（坑位记录）：

- **特殊权限不可弹窗**：2/3/4/5/6 全部只能跳系统设置页（官方 Special app
  access 语义），引导页负责解释为什么 + ON_RESUME 回填状态；
- **targetSdk 28 下的通知**：Android 13+ 对 targetSdk<33 的应用默认授予通知，
  但用户可关 —— `areNotificationsEnabled()` 统一覆盖两种形态，运行时弹窗
  仍显式发起（v1 既有正确做法，保留）；
- **电池优化与 MainActivity 一次性弹窗撞车**：v1.4.4 #4 的
  `maybeRequestBatteryOptimizationExemption()` 会在首启直接弹系统豁免
  对话框（盖在引导页上）。现在引导未完成时压制该一次性弹窗（引导第 5
  步负责），完成引导但跳过该步的用户由老逻辑下次冷启动兜底补问；
- **Play 政策注记**：官方文档明确 Google Play 限制 MANAGE_EXTERNAL_STORAGE
  与直接请求电池豁免的使用场景 —— 本应用为侧载发布（targetSdk 28 红线），
  不经 Play 分发，不受该政策约束；文档仍按官方推荐顺序排列步骤
  （普通运行时权限 → 特殊权限 → 通知）；
- **SAF 持久化授权**：选定文件夹后立即
  `takePersistableUriPermission(uri, READ or WRITE)` —— chaos-crash-audit
  C-09 的教训（附件 content URI 未持久化，重启即失效）不允许重演。

## 3. 工作区选择（引导第 8 步）

两个互斥选项，选择即时持久化（引导中途被杀进程也不丢）：

- **操控所有文件（默认）**：`workspaceScope = "all"`，依赖步骤 2 的
  所有文件访问权限；
- **指定工作区文件夹**：`workspaceScope = "folder"`，SAF 系统选择器选目录
  （`ActivityResultContracts.OpenDocumentTree`），持久化授权 tree URI 存
  `workspaceFolderUri`，显示名从 `DocumentsContract.getTreeDocumentId`
  解析（documentId 形如 `primary:Download/Foo`，取路径末段；framework
  API，无需引入 documentfile 依赖）存 `workspaceFolderName`。

跳过 = 维持默认「操控所有」；就绪页回显当前选择。

**Phase 2（后续 issue，本 PR 不含）**：引擎侧接线 —— 文件工具按
`workspaceScope` 收敛沙箱（folder 模式经 DocumentFile 桥读写 tree URI；
all 模式维持现状），并把选择注入 Agent 系统提示词的 Live Environment 段。
本 PR 先把选择记录为持久化配置 + 就绪页回显，避免一次性改动工具沙箱
执行链（RiskAwareToolGate / code_* 工具 / 终端 bind mount 三处语义）。

## 4. 完成标记版本化

`AgentSettings` 新增 `onboardingVersion: Int = 0`：

- 门控（MainActivity）：`onboardingCompleted && onboardingVersion >= 2`
  才进主界面 —— v1 完成老用户（version 0）升级后重看一次新引导，与
  v1「老用户重看一次」的布道语义保持版本化延续；
- 完成回调同时写 `onboardingCompleted = true` + `onboardingVersion = 2`；
- 存量 JSON 向后兼容：`ignoreUnknownKeys` + 缺省 0，无需迁移。
- v3（2026-12）：版本升到 3（门控 `onboardingVersion >= 3`），
  已完成 v2 的老用户升级后同样重看一次；「关于」页新增重看入口，见 §7。

## 5. 代码结构

```
app/src/main/kotlin/com/arox/agent/ui/screen/onboarding/
├── OnboardingScreen.kt            五页 Pager 编排 + OnboardingFlow.CURRENT_VERSION（520→365 行，拆分后更小）
├── OnboardingPermissionSteps.kt   [新] 八步模型 + 判态 + 设置页 Intent 构建（纯 Kotlin，零 Compose）
├── OnboardingPermissionsPage.kt   [新] 授权步骤列表页（卡片 + 进度徽标 + ON_RESUME 回填）
└── OnboardingWorkspacePage.kt     [新] 工作区选择页（SAF + takePersistableUriPermission）
```

- 判态/Intent 收敛在 `OnboardingPermissionSteps.kt` 一个文件，与
  PermissionsScreen 的既有 API 用法同源（`MANAGE_APP_OVERLAY_SETTINGS`
  字面值等惯例一致）；
- 卡片骨架复用抽屉权限页 PermissionCard 形态（44dp 圆形图标 chip +
  StatusPill + 12dp 卡片半径），叠加引导序号徽章与「无需/进阶」态；
- Manifest 新增 `WRITE_SETTINGS` + `REQUEST_INSTALL_PACKAGES` 声明
  （均带用途注释；后者同时解锁 UpdateDownloader 的应用内自更新安装流）；
- 字符串 `onboarding_*` 新增 34 键，values 与 values-zh 严格 1:1 镜像，
  清理 5 个 v1 死键（onboarding_perm_title/desc/optional/request/retry）。

## 6. 验证

| 项 | 结果 |
|----|------|
| `scripts/check_file_size.sh` | ✅ 新文件最大 395 行（预算 1200） |
| `scripts/check_code_quality.sh` | ✅ 无反射派发 / 无 printStackTrace |
| `python3 scripts/kotlin_balance.py <改动文件>` | ✅ 括号平衡 |
| `:app:compileDebugKotlin` | CI（pr 触发 app-compile job） |
| `:app:testDebugUnitTest` | CI 同上 |

真机回归建议（CI 无法覆盖的路径）：

1. Android 13+ 真机：第 7 步通知弹窗 → 拒绝 → 再点 → 状态回填；
2. Android 11-12：步骤 1+2 逐项授权，从设置页返回进度徽标即时 +1；
3. Android 10 及以下：步骤 2 显示「无需」，步骤 1 走运行时弹窗；
4. 工作区 SAF 选择后杀进程重启 → 就绪页仍回显所选文件夹（持久化授权生效）；
5. 老版本升级（onboardingCompleted=true）→ 首启重看 v2 引导一次。

## 7. v3（2026-12）：M3 过渡页面

产品反馈「新手引导没有 M3 过渡页面」—— 引导整体重做为 Material 3 体验，页数
从五页变六页（新增页 0 品牌过渡页），完成标记版本 2 → 3。权限判态 / 跳转 /
零门控跳过策略与工作区 SAF 逻辑一律不变（`OnboardingPermissionSteps.kt` 未改动），
本次只动展示层与编排。

### 7.1 页面结构（v2 → v3）

| 页 | v3 | 说明 |
|----|----|------|
| 0 | **品牌过渡页**（OnboardingSplashPage） | 全幅 Surface：色调容器里的 Logo 缩放 + 淡入，应用名 / 标语错峰跟进，底部细 `LinearProgressIndicator` 与自动前进共用一条时间线 —— 约 1.2s 填满即进入欢迎页，点按任意处可提前。只自动前进一次：回滑到本页时定格为静态品牌页（`splashConsumed` 随 `rememberSaveable` 恢复） |
| 1 | 欢迎 | Hero `ElevatedCard`（Logo 色调容器 + 应用名 + 标语）+ 定位一句话 |
| 2 | 核心能力 | 单张 `ElevatedCard` 承载四条 M3 `ListItem`（leading 图标容器 + 标题 + 说明），行间发丝分隔线 |
| 3 | 权限 | 每步一张 `ElevatedCard` + M3 `ListItem`：leading 状态图标色调容器，headline = 序号 / 「进阶」徽章 + 标题，supporting = 说明，trailing = 状态 `AssistChip`（去授权 / ✓ 已授权 / 无需；停用态换可读的容器色）。顶部进度徽标改为 `LinearProgressIndicator` + 「已授权 x / y」文案。ON_RESUME 回填 / 零门控跳过全部不变 |
| 4 | 工作区 | 两个选项各一张 `ElevatedCard` + `ListItem`（leading 单选钮 + 图标容器）；「操控所有」整卡可点选，「指定文件夹」卡内 `FilledTonalButton` 拉起 SAF 选择器，已选定回显当前工作区 |
| 5 | 就绪 | Hero 色调容器 + `OutlinedCard` 上手路线（含工作区摘要 `ListItem`） |

### 7.2 骨架与动效

- `Scaffold` + `contentWindowInsets`：内容不压系统栏（edge-to-edge 下由
  innerPadding 承担；API < 30 的 decor-fits 路径 insets 为零，同样成立）；
- Pager 全幅，顶部 chrome（页码 `x / y` + 跳过 + 细进度条 `page / (COUNT - 1)`）与
  底部 chrome（药丸分页指示器 + 主按钮）**悬浮在 Pager 之上**：过渡页整体隐藏
  chrome 保持全幅，内容页按 `OnboardingTopChromeHeight` /
  `OnboardingBottomChromeHeight` 预留上下内边距；
- 页面入场：`MutableTransitionState(false → true)`「组合即播放」，各片段
  （hero → 标题 → 正文 → 卡片）按 70ms 错峰淡入 + 自下而上轻移（`PageEntrance`），
  HorizontalPager 把页面组合进来时动画重放，离开即丢弃；
- 分页指示器：药丸圆点，选中项 `animateDpAsState` 拉宽到 24dp，
  `animateColorAsState` 过渡主色；每枚套 32dp 触控区可点击跳页（只画内容页）；
- 底部主按钮回归默认 M3 高度与形状（移除自定义 14dp 圆角 / 52dp 高）；
- 颜色全部取自 `MaterialTheme.colorScheme`（无硬编码色），深浅主题自适应。

### 7.3 重看入口与版本升级

- 「关于」页新增「重新查看新手引导」（`ReplayOnboardingCard`：M3 `ListItem` +
  `OutlinedButton`，排在问题反馈之后）—— `AboutScreen(onReplayOnboarding)` 由
  ApexRoot 注入 `appVm::replayOnboarding`，`AppStatusViewModel.replayOnboarding()`
  经 `SettingsRepository.updateAgentSettings { copy(onboardingCompleted = false,
  onboardingVersion = 0) }` 回滚标记；MainActivity 门控监听同一 StateFlow，下一帧
  切回引导页，走完后主界面恢复（每页都可跳过，代价极低）。
- `OnboardingFlow.CURRENT_VERSION` 2 → 3：门控 `onboardingVersion >= 3` ——
  已完成 v2（版本 2）的老用户升级后首启重看一次新引导；完成后写回版本 3。
  StartupWatchdog 的崩溃回滚路径不变（仍写 false / 0）。

### 7.4 代码结构（v3）

```
app/src/main/kotlin/com/arox/agent/ui/screen/onboarding/
├── OnboardingPages.kt            [新] 页序常量 + 进度换算（纯 Kotlin，有单测）
├── OnboardingComponents.kt       [新] 入场动效 / 居中骨架 / 页头 / 图标容器 / 徽章
├── OnboardingSplashPage.kt       [新] 品牌过渡页
├── OnboardingContentPages.kt     [新] 欢迎 / 核心能力 / 就绪
├── OnboardingScreen.kt           Scaffold + Pager + 顶部 / 底部 chrome + 指示器 + CURRENT_VERSION
├── OnboardingPermissionsPage.kt  权限页（M3 ListItem + AssistChip + 进度条；逻辑不变）
├── OnboardingWorkspacePage.kt    工作区页（M3 卡片 + 单选钮；逻辑不变）
└── OnboardingPermissionSteps.kt  判态 / Intent（未改动）
```

- 字符串新增 `onboarding_page_counter` / `onboarding_page_jump` /
  `about_replay_onboarding_title` / `about_replay_onboarding_desc` /
  `about_replay_onboarding_action`，values 与 values-zh 1:1 镜像；
- 单测 `OnboardingPagesTest`：页序常量、进度换算（越界钳制 / 单调）、权限进度
  分母口径（「无需」不计入、检测未回来为 null）；
- 真机回归补充：过渡页 1.2s 自动前进与点按提前、回滑过渡页不再自动前进、
  「关于」页重看后走完引导回到主界面、深色主题下各页对比度。
