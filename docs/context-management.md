# 上下文管理（Context Management，2026-12）

> ReAct 主循环（`ApexAgentEngine.executeBuildLoop`）的上下文预算体系：从
> 「一个估算 + 一道压缩门」补齐为 **视图清理 → 校准估算 → 输出预留 →
> 滚动摘要 → 溢出恢复** 五层。本文是设计依据与落点对照；姊妹篇：
> 《code-output-mode.md》《minimal-output-style.md》。

## 一、依据（调研结论 → 设计取舍）

| 来源 | 结论 | 本仓落点 |
| --- | --- | --- |
| Anthropic《[Effective context engineering for AI agents](https://www.anthropic.com/engineering/effective-context-engineering-for-ai-agents)》（2025-09） | 上下文是**边际收益递减的有限资源**（context rot）：应求「最小的高信号 token 集」；工具被调用过、结果被处理之后，深历史里的原始结果没有再看的必要——**工具结果清理是最安全、最轻量的压缩形态**；压缩要保住「架构决策、未解 bug、实现细节」，丢弃冗余工具输出 | 工具结果清理先行（视图层），破坏性压缩后置 |
| Anthropic《[Context editing](https://docs.claude.com/en/docs/build-with-claude/context-editing)》 | `clear_tool_uses_20250919`：`trigger`（输入 token 触发线）/ `keep`（保留最近 N 个工具轮，缺省 3）/ `clear_at_least`（不足则不清，少扰动缓存）/ `exclude_tools`；**编辑发生在请求到达模型之前，客户端始终持有完整历史**；清理点会使前缀缓存失效一次 | `ToolResultClearingPolicy` 四参数同名；历史本体不动；`clearAtLeastTokens = 2000` |
| 同上「长时程任务」节 | Claude Code 的压缩 = 摘要 + 最近访问的文件；结构化笔记（NOTES.md）把状态落在上下文之外 | 既有 `SessionContextArchive` + `ContextSearch` / `ContextFetch`（#396）承担「笔记」角色，清理桩直接指向它 |
| Token 启发式实测（[chars/4 英文误差约 15%](https://dev.to/mukundakatta/check-token-count-before-you-hit-the-413-38n4)；[CJK 文本低估约 2.3 倍、真实会话偏差 22.7%](https://github.com/deepseek-ai/deepseek-harness/discussions/10153)） | 脚本盲的 chars/N 对中文 / JSON 密集会话系统性**低估** → 压缩门「合格」而服务端 400 | 用真实 `prompt_tokens` 反馈校准估算比例 |

## 二、五层预算体系

```
请求组装（每轮）
  buildMessages()
    ├─ repairDanglingToolCalls / stripConsumedHistoryImages（既有）
    ├─ assembledHistoryView()  ← ① 视图清理：旧工具结果 → 清理桩
    └─ [System(prompt)] + 视图
  估算 = 视历史 × ② 校准比例 + system + tools 载荷

压缩门（每轮迭代开始）
  触发线 = 窗口 × 阈值 − ③ 输出预留
  超线 → HybridCompressor（L1 截断 → L2 滑动窗口 → L3 LLM 摘要）
         └─ ④ 滚动摘要：旧摘要折进新摘要；轮次对齐；任务原文重注入

LLM 调用抛「超窗」
  └─ ⑤ 溢出恢复：强制压缩（更紧保留窗）→ 紧急裁剪（三级）→ 原地重试（≤2 次）
```

### ① 工具结果清理（视图层）—— `ToolResultClearer`

- **对象**：超出保留窗（最近 3 个工具轮）的**信封**工具结果；非信封结果
  （AskUser 回填 = 用户原话）与 `AskUser*` / `ContextFetch` / `ContextRecap`
  永不清理。
- **触发**：估算输入 > 窗口 × 0.6，且恒低于压缩门触发线——**清理永远先于
  破坏性压缩**；可清理量不足 2000 token 不动（`clearAtLeastTokens`）。
- **清理桩**保留信封与工具属性、字符数、单行头部预览与取回路径：

  ```
  <tool_output tool="Read" id="c1">
  [cleared: older tool result omitted to save context (6120 chars).
  Head: "package com.apex...". Re-run the tool for the current full
  content, or use ContextSearch / ContextFetch to read the original.]
  </tool_output>
  ```

- **无损**：`conversationHistory` 与持久化记忆保持原文，`ContextFetch` 的
  「#N 活跃」通道照常可取；配对不变（只换 tool 消息正文）。
- 系统提示词 Output Management 段新增一条说明，模型不会把清理桩当故障。

### ② 估算校准 —— `TokenCalibrator`

- 每次流尾 usage 帧到达，用「真实 prompt_tokens / 本请求估算」更新 EMA
  （α = 0.3），估算函数统一乘该比例（`TokenEstimator.estimate*(…, scale)`）。
- 样本纪律：估算 < 500 token 不采样；观测比例不在 [0.5, 2.5] 整体拒收
  （多半是口径不同而非分词差异）；比例钳制 [0.5, 3]。
- 作用域：**引擎实例级**（非全局）——不同模型 / 会话各自校准，测试之间零
  串扰；会话边界（清史 / 恢复）复位。
- 门把比例经 `ContextCompressor.updateBudget` 同步给压缩器：双方对「多大
  算超」给出同一个答案。

### ③ 输出预留 —— `AgentConfig.reserveOutputTokens`

- 触发线 = 窗口 × 阈值 − 预留（回复同样占窗口；压到刚卡线 = 模型没空间
  作答）。缺省 0 = 旧行为逐字节一致；Coding 引擎装配为窗口的 8%
  （钳制 1K..8K），门内再钳制到窗口的 1/4 以内。

### ④ 滚动摘要与切点 —— `CompressionBoundary`

两个压缩器（滑动窗口 / LLM 摘要）共用一套切点与头部规则：

- **头部**：`history[0] is System` 的旧假设修正为「头部连续 System 块」
  ——其中只有压缩产物（旧摘要 / 归档检索单）会被折叠丢弃，其余 System
  注记原样保留在头部。
- **不再累积**：旧摘要折进新摘要（启发式摘要顶部带 `Earlier summary`；
  LLM 摘要把它一并送进摘要提示词，降级摘要也原样带走）——此前每压一次
  多一条 `[CONTEXT COMPRESSED]`，永不合并。
- **轮次对齐**：条数切点先做孤儿 ToolResult 回扩（CR #D2 既有），再在
  ≤8 条内回看 User 轮首——整轮保留；更远则维持中段切。
- **任务原文重注入**：保留窗内没有任何用户消息时（单任务长会话被从任务
  中段切开），把最新用户原文以 `[CURRENT TASK]` 注记逐字放回摘要之后——
  摘要可能是转述，当前指令必须一字不差。

### ⑤ 溢出恢复 —— `ContextOverflowDetector` + `recoverFromContextOverflow`

- **判定**：沿 cause 链嗅 OpenAI / DeepSeek / 网关常见超窗文案
  （`LlmException.Http` 额外嗅完整响应体——分类器只把 body 前 200 字带进
  message）。主循环此前对它零分支：任务以「请求被拒绝」当场报废；三条
  kit 适配器各自嗅过，唯独主循环没有。
- **次序**：溢出判定**先于**配对自愈与工具降级——超窗报错体常含
  「tokens in the tools / functions」字样，同时命中工具降级关键词，降级
  重发只是把同一个超窗请求体再发一遍。
- **处置**：强制压缩（保留窗 = 常规的 1/3，经 `ArchivingCompressor` 无损
  归档）→ 仍高于目标（门触发线 × 0.7）则 `EmergencyContextTrimmer` 三级
  硬裁剪：旧结果硬截断 → 丢弃最老整轮 → 轮内切中段 + 任务原文重注入。
- **边界**：每任务至多 2 次；恢复无实质收敛（after ≥ before）时原始错误
  照常上浮——绝不吞错、不空转。无论成败都发射
  `ContextCompressed(strategy = overflow_recovery)`，UI 时间轴如实留痕。

## 三、文件地图

| 文件 | 职责 |
| --- | --- |
| `compression/ToolResultClearer.kt` | ① 清理策略 + 视图清理器 |
| `compression/TokenCalibrator.kt`、`TokenEstimator.kt` | ② 校准器 + 带比例的估算 |
| `compression/CompressionBoundary.kt` | ④ 切点 / 头部 / 重建的单一事实源 |
| `SlidingWindowCompressor.kt`、`LlmSummaryCompressor.kt` | ④ 接入边界规则与滚动摘要 |
| `compression/ContextOverflowDetector.kt`、`EmergencyContextTrimmer.kt` | ⑤ 判定 + 三级裁剪 |
| `engine/EngineContextOverflowRecovery.kt` | ⑤ 恢复流程（强制压缩 → 紧急裁剪 → 留痕） |
| `engine/EngineCompressionGate.kt`、`EnginePromptAssembly.kt` | 门与组装共用 `assembledHistoryView()`；输出预留；预算同步 |
| `HybridCompressor.kt` / `ArchivingCompressor.kt` / `ContextCompressor.kt` | `updateBudget`（校准比例 + 输出预留）贯通分层停止线 |
| `AgentConfig.reserveOutputTokens`、`CodeModule` | ③ 配置与生产装配 |

## 四、可观测性

- `AgentEvent.ContextCompressed`：常规压缩（strategy = 分层名）与溢出恢复
  （`overflow_recovery`）统一在时间轴显示「上下文压缩 X → Y」。
- 日志：`context overflow reported by provider — recovering (…)` /
  `token estimator calibrated: scale=…` / `溢出恢复裁剪的消息归档失败`。
- 诊断：`engine.tokenCalibrator.samples`（已采纳样本数）。

## 五、测试矩阵

| 测试 | 锁定 |
| --- | --- |
| `ToolResultClearerTest`（8） | 触发线 / 保留窗 / 配对不变 / 清理桩形态 / clear-at-least / 用户原话与排除工具 / 校准比例 |
| `TokenCalibratorTest`（5） | EMA / 低估上调与高估下调 / 样本拒收 / 钳制与复位 / 估算缩放（图片固定成本不缩放） |
| `CompressionBoundaryTest`（6） | 孤儿回扩 / 轮次对齐与回看上限 / 滚动摘要不累积 / 任务原文重注入 / LLM 摘要折叠 / 头部非压缩注记保留 |
| `ContextOverflowDetectorTest`（4） | OpenAI 文案 / cause 链完整响应体 / 深链与中文网关 / 非溢出不误判 |
| `EmergencyContextTrimmerTest`（5） | 已达标 no-op / A 级只截旧结果 / B 级丢整轮并归档 / C 级切中段重注入 / 短轮不动 |
| `EngineContextOverflowRecoveryTest`（4） | 恢复后重发本轮且请求变小 / 恢复无效直接报错 / 每任务两次上限 / usage 校准与拒收 |

## 六、未竟事项（后续 PR）

- **前缀缓存友好度**：系统提示词每轮重建，`## Active Extensions` 的思考档位
  行等易变段落在最前部，会让整段历史的缓存前缀失效——易变内容应移出首条
  消息或稳定化；
- `ContextStats` / `ContextPolicyGet` 的用量口径尚未乘校准比例（只读展示）；
- 思考块清理（Anthropic `clear_thinking_20251015` 同款）：本仓思考内容不进
  历史（`ThinkingChunk` 只走 UI 事件），暂无对应需求。
