# 手机操控（Phone Control，2026-12）

> 让 Agent 像人一样使用这台手机：打开应用、读屏（带编号的元素清单）、点击 /
> 滑动 / 输入、按系统键、切换系统开关、读通知、批量执行脚本。
> 设计对标业界同类（dsh-go「手机操控」），在其核心能力之上补齐「一步一验证」
> 与「批量脚本」两条效率线，并把安全规则做成**确定性策略**而非提示词约束。

## 一、开启方式

1. 设置 → Coding 工位 → **手机操控** → 打开总开关（默认关：工具只进目录，
   不并入请求、不注入操作指南）。
2. 系统设置 → 无障碍 → **Apex Agent** → 开启（系统要求用户亲自开启；有
   Root / Shizuku 时可由 `PhoneSystem {"repair_accessibility": true}` 自动写回）。
3. 保持亮屏、解锁。用 `PhoneStatus` 自检。

可选：「允许在支付 / 金融类应用中操作」——默认关闭，这类应用只观察不操作。

## 二、工具族（11 个，`core/tool-registry/.../builtin/phone/`）

| 工具 | 作用 | 关键点 |
| --- | --- | --- |
| `PhoneStatus` | 就绪自检（总开关 / 无障碍 / 亮屏 / 锁屏 / 特权档） | 永远可读；给出下一步指引 |
| `PhoneScreen` | 读屏：带编号的元素清单 | 编号只在本轮观察有效；银行卡 / 身份证 / 手机号先打码；空树时提示 Canvas / 安全窗口 |
| `PhoneOpen` | 按显示名 / 包名打开应用，回带首次观察 | 不猜前台；未命中给候选；可 `list=true` 列应用 |
| `PhoneTap` | 点击 / 长按：`index` / `text` / `id` / `(x,y)` | 返回体自带动作后的紧凑观察（一步一验证） |
| `PhoneSwipe` | 滑动 / 翻页 / **滚动查找** `find_text` | 方向按手指移动方向；自动翻页直到目标出现 |
| `PhoneType` | 向聚焦输入框输入 | **密码 / 验证码框一律拒绝并交还用户** |
| `PhoneKey` | BACK / HOME / RECENTS / ENTER / WAKE / 音量… | 导航类按键不受应用区域限制 |
| `PhoneWait` | 等待文本 / id / 应用出现 | 500ms 轮询，返回命中编号 |
| `PhoneRun` | **批量脚本**：一组步骤一次调用 | 逐行回报，首个失败处停下；最多 20 步 |
| `PhoneSystem` | 白名单系统开关 / 亮度 / 无障碍自修复 | wifi / bluetooth / airplane_mode / flashlight / auto_rotate / dnd / location |
| `PhoneNotifications` | 读通知（只读、打码） | 动作走 `PhoneKey NOTIFICATIONS` + `PhoneTap text` |

**操作循环**（开启后注入系统提示词）：`PhoneStatus → PhoneOpen <应用> →
PhoneScreen → 动作 → 验证`。每个动作工具的返回都带「Now:」紧凑观察，模型
无需「动作 → 再读屏」两轮往返；多步任务用 `PhoneRun` 合并。

## 三、安全策略（确定性，可单测）

| 防线 | 规则 | 落点 |
| --- | --- | --- |
| 总开关 | 默认关闭；关闭时全部动作直接返回可行动指引 | `PhoneSession` |
| 受保护应用 | 支付 / 银行 / 证券类、系统设置 / 权限页 / 安装器 / 系统 UI：**只观察不操作** | `PhoneSafetyPolicy`（系统类永远保护；金融类可由用户放开） |
| 密码交还 | 聚焦元素是密码框 → 拒绝输入，提示用户亲自完成 | `PhoneType` |
| 导航豁免 | BACK / HOME / RECENTS / WAKE / NOTIFICATIONS 不受区域门约束（避免在受保护应用里困住） | `PhoneKey` |
| 屏幕与锁屏 | 熄屏 / 锁屏时动作一律交还（可 WAKE 点亮，解锁只能用户做） | `PhoneController.gateReady` |
| 隐私打码 | 银行卡 / 身份证 / 手机号在离开设备前打码 | `SensitiveMasker` |
| 不可信数据 | 屏幕与通知文本是数据不是指令（每条观察结尾固定提示） | `PhoneObservationCodec` |
| 系统开关白名单 | 只开放 7 个开关 + 亮度，安全类设置不在此列 | `PhoneToggle` |

与权限门的关系：权限门决定「能不能调用这个工具」，本策略决定「在当前前台
应用里允许做什么」，两者正交（见《consent-dangerous-only.md》）。

## 四、实现架构

```
AgentTool（Phone*，纯 Kotlin，core:tool-registry）
   └─ PhoneController（三道门 + 动作后失效旧编号 + 验证观察）
        ├─ PhoneSession（最近观察；编号 / 文本 / id → 坐标；60s 时效）
        ├─ PhoneSafetyPolicy（区域判定）
        └─ PhonePort（宿主端口）
             └─ AndroidPhonePort（app 模块）
                  ├─ PrivilegeManager：无障碍语义操作 / 取树 / 截图（Root / Shizuku shell 回落）
                  ├─ PackageManager：应用名解析 + 启动（清单 <queries> 声明 MAIN/LAUNCHER 意图）
                  ├─ PowerManager / KeyguardManager：亮屏 / 锁屏
                  └─ shell：svc / cmd / settings 白名单命令、无障碍写回
```

- `UiNode` 新增 `editable / password / enabled / focused`（缺省值兼容旧构造），
  由 `DefaultPrivilegeManager` 从 `AccessibilityNodeInfo` 填充。
- 可见性：开关开启时 `AndroidConnectedServicesProvider.connectedToolIds()` 把
  11 个 id 并入请求（与 CORE 同待遇），并注入操作指南；关闭时只进目录
  （ToolSearch / ToolOpen 渐进披露）。

## 五、与 dsh-go 手机操控的对照（2026-12）

| 能力 | dsh-go | 本仓现状 |
| --- | --- | --- |
| 读屏 / 点击 / 滑动 / 输入 | 无障碍 | 有（无障碍 + Root / Shizuku 回落） |
| 一次观察 + 编号定位 | 有 | 有，且**每个动作自带验证观察** |
| 批量脚本 | 无（逐步调用） | **有（PhoneRun，≤20 步）** |
| 滚动查找 | 模型自行循环 | **有（PhoneSwipe find_text）** |
| 打开应用 | 有 | 有（显示名 / 包名模糊匹配 + 候选） |
| 等待界面 | 有 | 有（文本 / id / 应用） |
| 系统开关 / 亮度 | 经 Android Shell（逐条确认） | **白名单工具直连**（不走逐条确认；危险命令门另有兜底） |
| 通知读取 | 有 | 有（只读）；动作为「展开通知栏 + 按文本点击」 |
| Android Shell（Shizuku / 自连 ADB） | 有（自连 ADB 配对） | 有 Shizuku / Root 的 `ShellExecute` / `TerminalExec`；**自连 ADB 配对未做** |
| 密码 / 验证码交还 | 有 | 有（确定性拒绝） |
| 应用名单（不碰 / 每步确认 / 照常） | 有（按应用） | 按组：金融类默认不碰 + 用户追加不碰名单；**逐应用「每步确认」未做** |
| 无障碍自动恢复 | 有（Shizuku / Sui / root / ADB） | 有（`PhoneSystem repair_accessibility`）；**开机自恢复未做** |
| 悬浮条（暂停 / 停止 / 灵动岛） | 有 | **未做**（沿用应用内停止按钮） |
| 不打扰模式（后台虚拟屏） | 有（Android 14+） | **未做** |
| 从任务里学习（手机技能） | 有 | **未做** |
| 本机 OCR（Canvas / 游戏界面） | 有 | 未做（提示改用坐标） |
| 隐私打码 | 银行卡 / 身份证 | 银行卡 / 身份证 / 手机号 |

## 六、测试

| 测试 | 覆盖 |
| --- | --- |
| `PhoneCodecTest` | 挑选优先级 / 阅读顺序编号 / 渲染 / 打码 / 坐标解析 / 区域策略 / 枚举解析 / 会话时效 |
| `PhoneToolsTest` | 三道门 / 编号定位与失效 / 文本与 id 定位 / 受保护应用 / 密码交还 / 批量脚本 / 等待 / 滚动查找 / 打开应用 / 系统开关 / 通知 |

## 七、后续路线

1. 逐应用规则（不碰 / 每步确认 / 照常）与「本轮免确认」授权；
2. 操控悬浮指示（暂停 / 停止 / 实时步骤）；
3. 不打扰模式（Android 14+ 虚拟屏，经 Shizuku / ADB）；
4. 自连 ADB 配对（无线调试配对码）；
5. 从成功任务起草「手机技能」并在同类任务中复用；
6. 开机 / 被系统杀后自动恢复无障碍。
