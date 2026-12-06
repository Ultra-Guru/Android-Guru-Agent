# M3 导航抽屉重建 —— 分区 / 筛选 / 宽屏导航栏

> 状态：已实施 · 分支 `feat/m3-drawer` · 任务 UI-1
> 需求原话：「全面增加M3组件，左侧抽屉做的太单调」
> 前置：[ui-quality-audit-2026-08-27.md](ui-quality-audit-2026-08-27.md)（UI-013 / UI-024 / UI-043 抽屉相关条目）· [liquid-glass-system.md](liquid-glass-system.md)（玻璃体系）

## 1. 一句话

左侧抽屉从「15 个自定义玻璃项平铺」改为纯 Material 3 结构：分区标题 + 标准 `NavigationDrawerItem` + 品牌头部卡（版本号 / 实时状态标签）+ 目的地筛选；宽屏（窗口宽度 ≥840dp）额外常驻 `NavigationRail`。导航模型与返回栈零改动。

## 2. 改了什么

| 位置 | 之前 | 现在 |
| --- | --- | --- |
| 目的地面板 | `GlassNavigationItem` 平铺 15 项，无分区、无选中语义 | `NavigationDrawerItem` × 15，按四个分区排列，分区标题吸顶 |
| 头部 | 硬编码「APEX//AGENT」+ 渐变底 | `ElevatedCard`：应用名（`app_name`）+ 版本号胶囊 + 状态标签行 |
| 筛选 | 无 | `OutlinedTextField` 按名称子串过滤（忽略大小写），空分区隐藏，无命中显示提示 |
| 关于 | 固定底部玻璃项 | 固定底部 `NavigationDrawerItem`，有新版时 badge 槽位显示「有新版」 |
| GitHub 状态 | 自绘 Surface 行 | `ListItem` + `BadgedBox`（连接态色点） |
| 背景 | 氛围渐变 + 逐项 backdrop 采样 | 移除：纯 M3 配色，MINIMAL / LIQUID_GLASS 同一套代码 |
| 宽屏 | 无适配 | ≥840dp 常驻 `NavigationRail`（7 个高频入口 + 汉堡钮开完整抽屉） |

## 3. 采用的 M3 组件清单

| 组件 | 用途 | 位置 |
| --- | --- | --- |
| `ModalDrawerSheet` | 抽屉容器（原有，保留） | `ui/drawer/ApexDrawerContent.kt` |
| `NavigationDrawerItem` | 全部 15 个目的地 + 关于 | `ui/drawer/ApexDrawerContent.kt` |
| `ElevatedCard` | 品牌头部卡 | `ui/drawer/ApexDrawerContent.kt` |
| `AssistChip` | GitHub 连接态标签（点击进设置页 GitHub 分区） | `ui/drawer/ApexDrawerContent.kt` |
| `OutlinedTextField` | 目的地筛选框 | `ui/drawer/ApexDrawerContent.kt` |
| `ListItem` | 底部 GitHub 连接状态 | `ui/drawer/ApexDrawerContent.kt` |
| `BadgedBox` / `Badge` | GitHub 图标连接态角标；关于项 badge 槽位 | `ui/drawer/ApexDrawerContent.kt` |
| `HorizontalDivider` | 固定底座分隔 | `ui/drawer/ApexDrawerContent.kt` |
| `NavigationRail` / `NavigationRailItem` | 宽屏常驻导航栏 | `ui/drawer/ApexNavigationRail.kt` |
| 自建小件 | `SectionHeader` / `DrawerBadge` / `StatusChip`（含 `StatusTone`） | `ui/component/m3/` |

## 4. 分组表

| 分区 | 字符串键 | 目的地 |
| --- | --- | --- |
| 工作台 | `drawer_section_workbench` | Code · Templates · Playground · GlassLab |
| 能力 | `drawer_section_capabilities` | UbuntuEnv（终端）· Browser · HubCenter（工具聚合中心）· Memory |
| 数据 | `drawer_section_data` | Usage · Storage |
| 系统 | `drawer_section_system` | Permissions · Vault · Log · Diagnostics · Settings |
| （不分组） | — | About：固定抽屉底部 |

分组与筛选是纯函数（`ui/drawer/DrawerSections.kt`：`groupDrawerDestinations` / `filterDrawerSections`），单测 `DrawerSectionsTest` 锁死 15 项全覆盖、分区归属顺序与筛选语义。新增 `DrawerDestination` 时必须在分组表登记，否则抽屉不显示。

## 5. 自适应规则

- `ApexRoot` 用 `BoxWithConstraints` 读窗口宽度：`maxWidth ≥ 840dp`（M3 expanded 尺寸档）时渲染 `Row { ApexNavigationRail; Scaffold }`；否则 `Row` 内只有 `Scaffold`，布局与改造前一致。
- 导航栏条目：Code · Templates · Terminal · Browser · Market · Memory · Settings；顶部汉堡钮仍打开完整模态抽屉（全部目的地只出现在抽屉里）。条目区可纵向滚动，横屏矮窗不裁末项。
- 两处入口共用同一个 `onDestinationSelected`（顶层替换语义 + 收输入法 + 收抽屉）与 `currentDestination`；当前目的地不在导航栏内时全部不选中。

## 6. 有意不动

- 设置页的二级抽屉 `ui/screen/settings/SettingsDrawer.kt`；
- `NavigationBackStack`（手搓返回栈）与 `destinationFromRoute` 映射、scrim 点击捕获层、返回键链路；
- `GlassNavigationItem` 等共享玻璃组件本体（其它页面仍在用）；
- 液态玻璃风格下抽屉的玻璃化：抽屉改走纯 M3，玻璃部件的扁平短路仍收敛在 `GlassSurface` 单点，不受影响。

## 7. 订阅纪律

抽屉只收集三个低频 `StateFlow`：GitHub 连接态、网络在线态、更新横幅可见性；筛选是本地状态。抽屉收起时清空筛选并释放搜索框焦点（抽屉内容常驻组合树，不清会残留上次结果与悬空键盘）。原氛围背景与逐项 backdrop 采样整体移除，关闭态不再持有任何玻璃层。
