<!-- pr: mcode-kernel-runner-and-gates -->

- Mcode 内核运行器接线（Spec 2.2 修订 §6.3）：`AgentConfig.kernelLoopEnabled`（默认关，K8 迁移开关）开启时 `ApexAgentEngine.execute` 分流到 `SgcKernel` —— `EngineKernelHost.newRun()` 装配端口、事件经 `KernelEventMapper` 回到既有 `AgentEvent` 流，UI / ViewModel / 记忆零改动；关闭时旧 ReAct 循环字节不变
- 三个桥：澄清（内核 `ClarificationRequested` → 复用 `awaitUserInput` 的 #340 注册先行 / 5 分钟超时 / abort 收口，超时与取消回填 `skipped` —— 沉默绝不等于默许）；取消（`abort()` → `KernelControl.cancel`，N-09 至多再跑 1 个原子动作，未派发零副作用）；历史（内核转写追加 `conversationHistory`、先前历史以有界前情进 systemContext，记忆沉淀与压缩照常工作）
- §4.4 两门合一（引擎侧）：`UnifiedConsentLedger` —— `CommandPermissionGate`（自由文本命令）与 `DeviceIntentGate`（DCP 结构化意图）的用户答复落同一本会话账本；放行查询按 issuer 隔离，`allow_once` 永不产生会话放行，deny 也入账；放行判定仍走各门自身逻辑（零回归）
- DCP 结果码进统一错误表（B2 / §4.4 落地映射）：`DcpResultCodes` 从工具 JSON 输出提取 `"error":"<CODE>"`（只认 `ErrorTaxonomy.DCP` 登记码）；`ReasonCodeBridge.toCause/toReasonCode(dcpCode)`；`FailureClassifier` 增 2b 步（同意 / 陈旧 token / 渠道拒绝绝不进重试阶梯）；`EngineToolDispatcher` 把 DCP JSON 失败如实落败（旧判定会误判成功）
- `RecoveryPlanner.buildUnifiedFailureNote`（B2 收口）：引擎重试耗尽处注入处置提示 —— 结构化码 → DCP 码 → 启发式同一优先级，经 `ReasonCodeBridge.toLegacy` 写明 FailureClass 与处置路线；A68.2「重试耗尽 → 恢复提示」此前从未接线，legacy 签名原样保留
