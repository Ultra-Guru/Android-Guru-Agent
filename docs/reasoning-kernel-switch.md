# 推理内核切换：Mcode SGC 内核成为可选主路径（2026-12）

> 设置 → Coding 工位 → **推理内核**：经典 ReAct（默认）/ Mcode SGC 内核（实验）。
> 本篇说明为什么之前「内核落了却用不上」、这次补了什么、还差什么。

## 一、之前的两个硬伤

Mcode 推理内核（`core:mcode-kernel` 的 `SgcKernel`，PR #990–#996 落地）只有
`AgentConfig.kernelLoopEnabled` 一个开关，而**全仓没有任何设置写入它**——真实
用户永远跑不到内核。更糟的是即便打开，内核路径在产品上也不可用：

1. **没有回答通道**。内核以 `plan_delta` 为唯一行动通道，每一步都必须产出
   动作，运行由验证器终态收场——模型从不被要求「写下给用户的最终回答」。
   旧接线（`KernelEventBridge`）只映射工具步骤 / 澄清 / 终态判定，
   `ResponseChunk` / `ResponseComplete` 一个都不发：时间轴上只有工具胶囊和
   「终态判定」，**没有回答气泡**。
2. **模型的正文与思考被丢弃**。`EngineModelGateway` 消费模型流时只取工具
   调用，`chunk.content` 累进转写却不呈现、`reasoningContent` 直接丢——用户
   看不到 Agent「边想边说」。

## 二、本次补齐（宿主侧，内核协议零改动）

```
EngineModelGateway ──(正文 / 思考分片)──▶ EngineNarrativeQueue（线程安全队列）
                                              │ 每个内核事件之前排空
                                              ▼
                                   KernelNarrativePresenter（开合状态机）
                                              │ ResponseChunk / ThinkingChunk
EngineKernelRunner ── Completed ──▶ 补发 ThinkingComplete / ResponseComplete
                                   └─▶ 转写落历史 → 收尾报告调用（EngineKernelClosingReport）
                                          ResponseChunk… → ResponseComplete → 写入会话历史
```

| 组件 | 职责 |
| --- | --- |
| `EngineNarrativeSink` / `EngineNarrativeQueue` | 网关把分片入队（非 suspend：网关的流可能在子协程里被内核收集，宿主 `emit` 只能发生在运行器自己的收集协程） |
| `KernelNarrativePresenter` | 与 UI 会话的收口语义严格对齐：正文流出即收口思考卡；工具开跑即清空 pending（不再为其补发 Complete）；收尾只对仍挂着的思考 / 正文补 Complete；全程只有思考 → 推理兜底为回答（与 ReAct 的 reasoning-only 兜底同语义） |
| `EngineKernelClosingReport` | 终态之后补一次收尾报告调用：转写（叙述 / 工具调用 / 回执摘录，有界）+ 终态判定 → 最终回答；流式流出并以 `ResponseComplete` 收口；写入会话历史（工具回合在前、回答在后）。失败绝不改写任务终态（确定性兜底文案） |

收尾报告对齐 ReAct 的语义：ReAct 的最后一轮「纯文本」同样是一次模型调用。

## 三、用户入口

`AgentSettings.reasoningKernel`：`classic`（默认）/ `mcode`。CodeModule 把它
映射为 `kernelLoopEnabled`（DI 快照语义，重启生效——与 Coding 引擎其它构造期
配置一致）。`classic` 下行为与旧版逐字节一致（K8 迁移开关纪律）。

## 四、测试

| 测试 | 覆盖 |
| --- | --- |
| `KernelNarrativePresenterTest`（6） | 分片映射 / 正文收口思考 / 工具开跑清空 / 收尾顺序 / reasoning-only 兜底 / 队列保序 |
| `EngineKernelRunnerTest`（+1，改 1） | 思考 + 正文 + 工具 + 收尾报告的端到端事件序与历史时序；金色路径的收尾兜底文案 |

## 五、还差什么（诚实的差距清单）

- **三条旧思考线仍在**：标准（standard-loop）/ 织造（loom-weave）/ 信使
  （courier-dispatch）与七档深潜画像并行存在。按《Mcode 架构方案 v0.2》的
  裁决，它们应退役为「预算画像 / 主循环 / 协议适配器」，由统一
  `ReasoningKernel`（即 SgcKernel）承载——本次只把新内核接成可选主路径，
  退役旧线需要先把下述差距补到可用。
- **内核路径的功能缺口**（相对 ReAct）：无工具参数流式预览（`ToolCallArgsDelta`）、
  无 PLAN / GOAL 模式接线（GoalVerifier 端口已就绪但未与 GOAL 协调器状态机打通）、
  无压缩门（内核转写回灌 `conversationHistory` 后才受压缩门约束）、
  无思考档位（七档画像不参与内核）。
- **真机零验证**：内核路径的全部证据是 JVM 测试（41 项端口 / 运行器测试 +
  本次新增）。标「实验」就是出于这个原因。

## 六、下一步建议

1. 内核路径补 `ToolCallArgsDelta` 等价物（plan_delta 分片预览）与 GOAL 模式接线；
2. 真机跑 20 个真实任务对照 ReAct：完成率、轮次、token、时延；
3. 达标后把默认切到 `mcode`，三条旧线降级为可选适配器并最终移除。
