<!-- pr: mcode-kernel-host-ports -->

- Mcode 内核宿主端口落地（Spec 2.2 修订 §6 清单第 1 条）：`SgcKernel` 现在可以用既有引擎的 `ModelRuntime` / `ToolRegistry` / `ToolExecutor` 跑起来。`:core:agent-engine` 新增 `EngineKernelHost`（每 run 端口束工厂 + `KernelSettings` / `ExecutorIdentity` 装配）与四个端口实现——`EngineModelGateway`（引用布局 → 模型消息，`plan_delta` schema 作为唯一行动通道下发，`LlmStreamChunk` 重编码为 OpenAI 形态 chunk，不伪造缺失字段）、`EngineToolDispatcher`（执行端最后两道门：装配成员 + 快照版本 B1；成败规则与既有工具执行同一；全量输出进 blob，回执只带摘录）、`EngineAssemblyRefresher`（引擎工具计划 → `ToolDescriptor` → 聚合器 ≤ 20 裁决，稳定 assembly_id，plan_epoch 由内核所有不自增）、`EngineGroundingPort`（环境探针 → 接地快照，无遥测时明示而非编造）
- `EngineGoalVerifierPort` 把既有 LLM 验收器接成内核第三级终态：开放式任务零断言，完成与否由验收器裁决（无可验收工作 → 未完成；验收器异常 → 无法判定，不伪造通过）
- `KernelRunScope`：每 run 的宿主侧共享作用域——装配 / 接地摘要 / 回执转写由各端口在内核顺序调用时同步登记，网关据此解析 `assembly_ref` / `ground_snapshot_ref` / `data_envelopes`，不依赖事件流收集时序
- `ReasonCodeBridge.toReasonCode`：`ToolErrorCode` → 执行器 6 个原子 `ReasonCode` 的唯一口径（参数类 → SCHEMA_INVALID、权限 / 沙箱 → CONSENT_REQUIRED、超时 → TIMEOUT、其余 → PRECONDITION_FAILED；`error_kind` 保留枚举名）
- 不改主循环、不改 `AgentConfig`；是否启用内核仍由特性开关 / 运行器决定。测试 41 项含**真实 `SgcKernel` 金色路径**（假 LLM `plan_delta` 调用 → 派发 → GoalVerifier → SUCCESS）
