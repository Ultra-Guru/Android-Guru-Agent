# 极简文字式输出（CodeOutputStyle.MINIMAL，2026-12）

> Coding 屏时间轴的第三种**视觉形态**：一步一行文字，全部可点击行内展开。
> 设置入口：设置 → 工作台 → Coding 工位 →「流水式输出UI」第三项
> **「极简文字式」**（持久化 `codeOutputStyle = "minimal"`，旧档无缝兼容）。
> 与《code-output-mode.md》（流式 / 整段 = 揭示时机维度）**正交**；
> 姊妹篇：《rikka-output-style.md》。

## 设计立场

用户需求：「流水式输出完全重构，改成极简文字式。例如调用工具显示『调用
工具 + 工具名』，调用命令显示『调用命令中』等等，都可以点击文字展开，
要绝对丝滑。」

- **文字即界面**：工具调用不再是一颗带图标井 / 徽标 / 进度条的胶囊，而是
  一行动词 + 对象——「调用命令中 · ./gradlew test」「读取 ·
  LoginViewModel.kt」「调用工具 · web_search」。思考是一行「思考中 · 4.2s」，
  结论是直铺的 Markdown。台面上没有卡片容器。
- **详情就地长出**：任何一行可点，详情（diff / 日志 / 推理全文）行内展开，
  不弹层、不跳转。展开 = 弹簧高度 + 淡入，行尾箭头旋转，下方条目随位移动画
  顺滑让位。
- **数据零分叉**：与另两档共享同一份 `CodeStreamSnapshot` 渲染通道、消息
  模型、滚动锚定与输出方式档语义——只差呈现语言，切换不丢任何条目。

## 三个正交维度

| 维度 | 枚举 | 语义 | 持久化字段 |
| --- | --- | --- | --- |
| 输出风格（本篇） | `CodeOutputStyle.TIMELINE / RIKKA / MINIMAL` | 视觉形态（皮肤 + 分段 + 交互） | `codeOutputStyle` |
| 输出方式 | `CodeOutputMode.STREAMING / COMPLETE` | 揭示时机（实时 vs 收束后一次性） | `codeOutputMode` |

极简文字式 + 整段 = 生成中仅加载进度卡，收束后一次性渲染全部文字行
（行默认折叠，点击逐行回看）。

## 渲染清单

| 条目 | 行文字 | 点击展开 |
| --- | --- | --- |
| 用户输入 | 右对齐轻底色文本 | — |
| 思考 | 在飞「思考中 · 实时秒表」/ 收束「思考了 N 秒」/ 短思考显正文首行 / 重试「重试中 · 第 N/T 次」 | 在飞 = 推理尾窗实时跟随；收束 = 全文（限高可滚）+「第 N 轮 · 档位 · 时长」 |
| 命令（BASH） | 在飞「调用命令中 · 命令首行」/ 收束「已执行命令 · …」 | 终端尾窗（执行期实时跟随，ANSI 清洗）+ 完整命令 · 耗时 · 退出码 |
| 读 / 写 / 编 | 在飞「读取中 / 写入中 / 编辑中 · 文件名」/ 收束用既有族名 | 写入期 = 实时代码窗；收束 = diff（CodeDiffView）+ 增删行 |
| 搜索 / 网页搜索 / Lint / 测试 / 计划 | 族名（在飞带「中」）· 查询或目标 | 输出尾窗 |
| MCP / 技能 | 「调用工具 · 工具名」 | 输出尾窗 + 服务器名 / 技能 id |
| Git 操作 | 「Git · 摘要」 | 结构化可视化卡（复用 GitOpVisualCard） |
| 验证轮次 | 「验证轮次 N · 通过 / 未通过 / 进行中」 | 轮内步骤行 |
| 状态 / 系统 / 中止 | 弱化小字说明行 | — |
| 错误 | 左侧色条 + 文案 | 「继续完成」（可重试时） |
| 文件清单 / 运行统计 | 「触碰 N 个文件 · 文件名」「完成 · 轮 · 工具 · 文件 · 失败 · 耗时」 | — |

行尾元数据按序拼接：失败 / 已中断 · `+增 −删` · `exit N` · 耗时（在飞 =
实时计时，≥100ms 才显示以免一闪而过）。

## 流水生命周期（自动展开 / 折叠 + 手动优先）

| 场景 | 自动行为 | 手动干预后 |
| --- | --- | --- |
| 命令执行期出现实时日志 | 展开跟随 | 点收起则保持收起到结束 |
| 写入 / 编辑参数流式期出现实时代码 | 展开跟随 | 同上 |
| 调用收束 | 自动折叠（详情留待点击） | 手动展开过的保持展开 |
| 思考 | **默认收起**（极简立场） | 点开后完全由用户掌控，收束不翻转 |

状态按 `callId` / `entry.id` 记忆，新一轮调用天然重置——与另两档的
「手动干预守护」同语义。

## 思考行的数据来源（思考链路完善，同 PR）

`StreamEntry.ThinkingEntry` 新增态势元数据：`iteration` / `level` /
`startedAt` / `durationMs`。会话（`CodeStreamSession`）经
`ThinkingMetaTracker` 从 `IterationStart` / `ThinkingStart` 归约落位，
`ThinkingComplete` 或任何防御性收口时定格时长；检查点同步持久化
（旧档读回即「未知」，新档旧 App 忽略未知键）。UI 不再自行起表——
滚动重建 / 检查点恢复不丢秒表。

引擎侧同步收口「思考段必须有终态」契约：降级提示 / GOAL 验收提示 /
空响应退避提示 / 流中途异常四条路径此前只发 `ThinkingChunk`，现均补发
`ThinkingComplete`（`EngineThinkingCompleteContractTest` 锁定）。标准线
kit 的事件集本身没有思考完成事件——在适配器边界由
`closeThinkingSegments()` 补齐（`KitThinkingContractTest` 锁定）；织造 /
信使两条线自带 Complete，无需处理。

## 动效语言（「绝对丝滑」的来源）

- 展开 / 收起：高度弹簧（微欠阻尼 0.85 / 0.9，自然减速收敛）叠加短淡入
  淡出——详情是「长出来」而不是「弹出来」；
- 行尾箭头：`rotationZ` 弹簧 180°，动画值只在 `graphicsLayer` 块内读取；
- 让位：行高变化时下方条目由 `Modifier.animateItem()` 的位移动画顺滑推开；
- 补锚：行内展开 / 收起后 350ms（弹簧收敛）再贴一次底，跟随态下展开的
  最后一条不悬在视口外；
- 隔离：实时耗时 / 秒表 / 呼吸点各自是独立组合域，高频刷新不重组整行。

## 文件地图

| 文件 | 职责 |
| --- | --- |
| `app/.../screen/code/stream/CodeStreamStyleHost.kt` | 三风格分派体（CodeScreen 的唯一接线点） |
| `app/.../screen/code/stream/minimal/MinimalStreamTimeline.kt` | 列表 / 锚定 / 完整档切片 / 等待位 / 补锚 |
| `app/.../screen/code/stream/minimal/MinimalLines.kt` | 条目分派 + 用户 / 结论 / 状态 / 错误 / 文件 / 统计 / 验证 / Git 行 |
| `app/.../screen/code/stream/minimal/MinimalToolLine.kt` | 工具调用行（动词 / 元数据 / 行内 diff / 日志 / 生命周期） |
| `app/.../screen/code/stream/minimal/MinimalThinkingLine.kt` | 思考行（秒表 / 尾窗 / 全文 / 态势行） |
| `app/.../screen/code/stream/minimal/MinimalMotion.kt` | 动效语言（弹簧规格 / 箭头 / 呼吸点 / 光标 / 等待位 / 行修饰） |
| `core/code-engine/.../stream/ThinkingMetaTracker.kt` | 思考态势归约（轮次 / 档位 / 起表 / 时长） |
| `res/values{,-zh}/strings_code.xml` | `minimal_*` 文案（中英 1:1 镜像） |

终端尾窗在本档不是独立末条（另两档是时间轴末尾的内联终端胶囊）——它长在
对应命令行的展开区里（`snapshot.terminalContent` 只喂给 `activeTerminalCallId`
那一行，其余行传空串，尾窗增长不重组无关行）。

## 无障碍

- 每个可点行 `Role.Button` + `contentDescription`（「动词 对象, 状态」或推理
  首行）+ `stateDescription`（已展开 / 已收起）；
- 等待位三点动画带 `contentDescription`（「思考中」）；
- 行高 ≥44dp（`minimalStepRow` 的 `heightIn(min = 44.dp)`）。
