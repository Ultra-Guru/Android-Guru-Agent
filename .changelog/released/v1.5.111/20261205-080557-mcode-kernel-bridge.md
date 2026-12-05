<!-- pr: mcode-kernel-bridge -->

- engine → kernel 第一条桥接（R8）：`:core:agent-engine` 新增 `engine/kernel/KernelEventMapper`（内核事件 → 既有 `AgentEvent`，callId = receipt_id，回执按 receipt_id 回填工具名）、`KernelEventBridge.toExecutionPlan`、`ReasonCodeBridge`（`ToolErrorCode` / `FailureClass` ↔ `CauseCode`、`RecoveryRoute` → `RecoveryAction`、`ReasonCode` → `UnifiedError`，A3-2 映射不削表）
- 不改主循环、不改契约字段；usage 缺失不编造 TokenUpdated；文案不含档位名
- CI static-analysis：`:core:mcode-kernel` 镜像编译提前到 `:core:agent-engine` 之前并加入其 classpath
