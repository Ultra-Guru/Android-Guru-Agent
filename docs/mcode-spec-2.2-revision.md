# Mcode Spec 2.2 修订 —— 从「骨架」到「接缝」

> 文档性质：对 Spec 2.1（00 / 01 / 04）与 RK-Spec 1.2.1（卷 01–06 + `mcode_contracts`）的**修订裁决与落地映射**。
> 结论先行：分层（L0–L5）、横切两子系统（Marketplace / ToolAggregator）、统一事件流（Action / Observation）、双 APK + IPC、三轴验收这套骨架是自洽的，不推翻；本版只修「接缝」——黑盒内核留下的空洞、验证器只做一层、回放与隐私默认互相矛盾、双 APK 信任在 Android 上不成立、现状基线过时且偏乐观。
> 落地位置：`:core:mcode-kernel`（PR #990）。本文每一条都标注了它被哪个类型 / 测试闭合；没有闭合的明确写「留白」。

---

## 0. 本版一览

| 编号 | 改哪里 | 动作 | 落地（模块内） | 验收 |
|---|---|---|---|---|
| R1 | 00 §2 / 01 §9 | 事实基线整表重做，全部数字脚本化 | `scripts/mcode_baseline.py` → `docs/mcode-baseline.json` | 每个数字有脚本出处；`--check` 可比对 |
| R2 | 00 §7 第 4 件 | Ubuntu / PRoot 不进默认路径、不进口径（V4 / V5 / V16 通过前） | 本 PR 不改终端路径；在 §9 留白登记 | 三项真机门禁绿前不得写进对外口径 |
| R3 | 02 全文 | ToolAggregator 改「提炼 v4 + 补缺」 | `assembly/ToolAggregatorPlanner` + `ToolDescriptor` | 命名空间 / `definition_hash` pin / 冲突检测 / `requiredCapabilities` 装配 / fallback 解析（`ToolAggregatorPlannerTest`） |
| R4 | 01 §10、§14 | consent / audit / dry-run 复用 DCP；两门合一 | `align/ConsentBook`（内核每 run 唯一账本）+ `ErrorTaxonomy.DCP` 映射 + 引擎侧 `UnifiedConsentLedger` / `DcpResultCodes`（§4.4 / §6.3） | 单次写操作弹窗数 = 1（`SgcKernelTest` 交互式同意用例）；两门答复同账（`UnifiedConsentLedgerTest`） |
| R5 | 03 新增 | 工具链钉死禁令 | 本 PR 不动版本目录；写进 §8 规则 | CI 检查 vendored 依赖是否影响版本目录（留白，待 03） |
| R6 | 01 §12、03 §7 | 体积与分发一等约束 | 留白（不属内核） | — |
| R7 | 04 §5.5 A3 | OOM / 密钥轮换 / 混沌审计固化为回归夹具 | 留白（不属内核） | — |
| R8 | 01 §5 | 新内核必须提供 `additionalSystemContext` / `patchConfig` 等价注入点；模式层不得 fork 主循环 | `KernelPorts`（端口注入）+ `KernelSettings`（装配期覆盖）+ `hooks/KernelHooks`（六枚举钩子） | 端口可替换、内核不持句柄（`SgcKernelTest` 全部用手写 fake 端口跑通） |
| R9 | 04 §4 | 对标表加 dsh-go；「超越」改为可测指标 | 留白：dsh-go 仓库链接未提供，任何描述都会是编的 | — |

---

## 1. 事实基线（R1）

Spec 2.1 写的「230+ 静态工具 / 77 CORE / 5,434 测试 / 18 条 CI」中至少三项与代码不符。本版规则：**写进 Spec 或对外口径的数字必须由 `scripts/mcode_baseline.py` 产出**，手填数字不得合入。

| 项 | Spec 2.1 写的 | 代码实际（脚本产出，随 PR 更新） | 口径修正 |
|---|---|---|---|
| CORE 工具 | 77 | `core_tool_count = 79`（`ToolTierPolicy.CORE_TOOL_IDS` 字面量） | 以脚本为准；`docs/tool-system-v4.md` 的「~45」与 `.spec/spec_canon.json` 的 77 都过期 |
| 静态工具总数 | 230+ | `tool_id_count`（`check_tool_ids.py` 同一扫描器解析出的声明 id 去重数） | 不再宣传工具数（ADR-09）；数字只作内部基线 |
| 测试数 | 5,434 | `jvm_test_count`（`core/*/src/test` + `platform/mcp-host` 的 `@Test` 注解数，不含 androidTest） | 两处口径由同一脚本产出 |
| CI 条数 | 18 | `workflow_count = 19` | `check_spec_canon.py` 继续把关 |
| 内核契约 | 未定义 | `kernel_contract_version = RK-Spec 1.2.1` | 三轴报告必填元数据（C-10） |

> 以上只读代码、不信 README：`app/build.gradle.kts` 自述 Ubuntu 链路「从未在真机验证」（R2 的依据）；`docs/tool-system-v4.md` 已写明 v4 渐进披露与 MCP `mcp__{server}__{tool}` 一等函数（Spec 01 §2 L4 的现状列需据此改写，MCP 改造量大幅下调）。

---

## 2. 结构性不足（A 级）逐条闭合

### A1 内核接口是「批处理式」，装不下交互式 Agent → 内核协议 v2

`loop/KernelProtocol.kt` + `loop/SgcKernel.kt`。Spec 2.1 §4.6 的 `query + assembly + terminal_spec + context → actions + verdict + trace` 四进三出**保留**为 `KernelRequest` / `KernelRunResult`；v2 在其外层补四个缺口：

| 缺口 | v2 形态 | 测试 |
|---|---|---|
| 流式 / 增量输出 | `run(): Flow<KernelEvent>`；动作在派发前先发 `ActionsEmitted`，每条回执 `ObservationReceived`、每次接地 `Grounded`、每次预算变化 `BudgetUpdated` | `happy path emits actions before observation…` |
| 取消 / 中断 | `KernelControl.cancel()` 每个 await 点生效；CANCEL 后至多再跑 1 个原子动作（N-09），未派发数计入 `KernelRunResult.undispatchedActions` | `cancel stops after at most one more atomic action` |
| 澄清（AskUser） | `ClarificationRequested` → `KernelControl.submitClarification`；轮次 ≤ N-10；策略 `TERMINAL`（只发 NEEDS_CLARIFICATION 终态）/ `INTERACTIVE` | `interactive consent prompts exactly once…`、`stale checkpoint under INTERACTIVE policy…` |
| 终态责任悬空 | 三级：`VerdictLevel.KERNEL_SELF → NAMED_VALIDATORS → GOAL_VERIFIER`；`VerdictJudge.adjudicate` 冲突以验证器为准 | `validator failure blocks success even when the goal verifier agrees` |
| 预算 / 中断宿主服务接口 | `RunBudget` 四类计数 + `KernelPorts`（ModelGateway / ToolDispatcher / AssemblyRefresher / GroundingPort / GoalVerifierPort / JournalStore / BlobStore / KernelIds / 时钟注入） | `step budget exhaustion ends INCOMPLETE…` |

黑盒边界未破：内核不持工具句柄、不探测权限、不读系统时间、不调随机数（重放 I1 / I2）。

### A2 编排资产变成空壳 → 驱动者 = SGC-Loop，资产改消费结构化对象

卷02 §13.4 的映射在本模块落实为：`TerminalSpec.success_policy / clarification_policy` 是 BUILD/PLAN/GOAL 的取值来源；`GoalVerifierPort` 只消费 `StateBelief`；澄清走 `ClarificationRequested` 单一出口；`RunLifecycle.toTaskStatusName()` 与 `Verdict.toTaskStatusName()` 一一映射（INCOMPLETE → PAUSED 而非 FAILED）；`AlignmentCheck` 只产 hint，`FailureClassifier` / `RecoveryPlanner` 的职责由 `ErrorTaxonomy.CauseCode.recovery` 承担。现有 `core/agent-engine` 的编排资产**保留**，接入方向只能是 engine → kernel。

### A3 终态判定责任悬空 → 六层命名验证器 + 三级裁决

`verdict/NamedValidators.kt`：`validate.data_envelope`（L0）/ `validate.page_state`（L1）/ `validate.aci`（L2）/ `validate.skill_manifest`（L3）/ `validate.mcp_binding`（L4）/ `validate.consolidation`（L5）。`VerdictJudge.judge` 实现卷02 §13.1 的固定顺序；`adjudicate` 保证 KERNEL_SELF 永远不能以 SUCCESS 存活（G2）。`KernelHooks.defaults()` 的 PRE_VERDICT 钩子把「未跑 validator_set 不得 emit 完成」做成内置规则。

### A4 回放承诺与「默认不采内容」冲突 → 回放三级 + EventEnvelope

`journal/ReplayLevel.kt`：`STRUCTURE`（默认：工具名 + 参数摘要 + 回执引用）/ `PARAMETERS`（显式开启：含参数，本地加密由宿主负责）/ `CONTENT`（调试开关：含 stderr 摘录，永不随 OTLP 外发）。`EventEnvelope(run_id, trace_id, span_id, consent_id, journal_seq)` 作为 journal / 审计 / trace 三存储共用的事件关联模型。`ReplayCheck` 把卷04 A4-7 六不变量 + 幂等计数做成机器校验（`ReplayCheckTest`，Q-07 移植）。

### A5 双 APK 信任机制在 Android 上不成立 → 重写

`trust/DualApkTrust.kt`：主路径 = **同签名 + signature 级自定义 permission**（`TrustMode.SIGNATURE_PERMISSION`，`sameSignature` 为唯一判据）；独立签名只作 `ENTERPRISE_INDEPENDENT` 选项，且必须同时具备 Play Integrity 证明与硬件密钥（`integrityAttested && hardwareBackedKey`），否则 `REJECTED`。`sharedUserId` 在任何路径下都是硬拒绝。原「证书指纹登记」不是平台信任根，已删除。

### A6 上下文生命周期缺失 → CognitiveContext 定形 + 确定性策展 + 三级回放

`context/CognitiveContext`（schema `cx@1`，无自由文本历史字段）、`context/ContextCurator`（M-05 确定性规则：增量 delta、use_count 只认执行回执、feedback 只认终态 / reason_code、剪枝留 `pruned_hash`、`open_constraints` 与 `StateCarry.must_carry` 永不剪、上下文坍缩四信号）。推理要压缩（K 窗口）、回放要全量（trace 全量 + `pruned_hash` 边界承诺）——两者归属已定：压缩只发生在 `CognitiveContext`，全量只在 trace。

---

## 3. 设计缺口（B 级）逐条闭合

| # | 不足 | 落地 | 测试 |
|---|---|---|---|
| B1 | CapabilitySnapshot TOCTOU | `assembly/CapabilityRegistry.check(callSnapshotVersion, required)`：调用携带版本、执行端校验，不匹配即 `CapabilityCheck.Lost` → `CAPABILITY_LOST`（`KernelSteps.emitAndObserve` 每条动作派发前校验；在途未发不派发） | `CapabilityRegistryTest` |
| B2 | 五套错误词汇无统一映射 | `error/ErrorTaxonomy`：`on_failure` / `ToolErrorCode` / JSON-RPC code / provider（LlmErrorText + ModelRuntimeException）/ journal status / `FailureClass` / DCP → `CauseCode`（封闭 19 码，带 `RecoveryRoute` / `fallbackEligible` / `reflectable` / `reasonCode`）；查不到落 `CODE_ERROR` 并保留原码；`fallbackToolId` 只在 `fallbackEligible` 时保留 | `ErrorTaxonomyTest` |
| B3 | L5 没有契约 | `memory/MemoryContract`：七个 `memory.*` 描述符 id、`RecallRequest(functional_key, intent_key, aci_version, variant, device_tier, granularity, max_items ≤ 8)`、`ConsolidationInput` + `ConsolidationGate`（只巩固终态 SUCCESS + 验证器通过 + 回执齐备）、`MemoryVersionPin`、`RecallKeyRules`（禁截图 hash / UI 指纹 / 坐标 / VT100 / DOM 序号作主键） | `MemoryContractTest` + L5 验证器 |
| B4 | 不变量 1 的未声明例外 | 本 PR 不改产品通道；在 §9 登记为待拍板（Intent / tile / 通知操作触发的动作是否经聚合层） | — |
| B5 | 「描述默认不可信」没有架构落点 | 落为两条代码约束：描述文本不参与 `definition_hash` 与任何控制流判定（`ToolDescriptor.computeDefinitionHash` 只覆盖语义字段）；`AdapterProfile` 字段名来自 profile 而非模型输出 | `ToolAggregatorPlannerTest` |
| B6 | TaskJournal 缺执行器版本 | `journal/TaskJournalEntry` 增 `executor_version_code` / `executor_sha256` / `kernel_contract_version`；`TaskJournal.staleCheckpoint` 四轴比对（执行器版本 / 槽位 / 协议 / 快照），任一不符 → `STALE_CHECKPOINT_AWAITING_USER`，不静默续跑 | `TaskJournalTest` + `SgcKernelTest` 两条续跑用例 |
| B7 | 跨 APK 更新无原子性 | `trust/PairingMatrix`（N/N-1 版本矩阵）+ `PairingUpdate`（主 APK 切新槽 → `AWAITING_EXECUTOR_UPGRADE` → 握手 OK 才 `COMMITTED`，否则 `ROLLED_BACK`；`commit()` 在未确认时回滚） | `DualApkTrustTest` |
| B8 | definition_hash 责任未落定 | builtin 由聚合层自算（`ToolDescriptor.computeDefinitionHash`），bundle / plugin 由市场计算、聚合层按 `expectedHashes`（market.lock）校验，不匹配即 `definition_hash_mismatch` 排除 | `ToolAggregatorPlannerTest` |

---

## 4. 关键裁决（本版拍板，可被 ADR 变更）

### 4.1 内核模块的位置与方向

Spec 01 §8 的目标目录写 `core/kernel` + `core/contract/rk`。本版合并为 **`:core:mcode-kernel`**：契约类型与内核实现放同一纯 JVM 模块，因为「先写接口」的对象（StateBelief / PlanDelta / …）与消费它们的内核在同一编译单元里才能做契约测试；7 份 JSON schema 随模块资源落盘（`rk/schemas/*.json`）并由 `ClosedLoopFixtureTest` 与 Kotlin 类型交叉校验。接入方向**只能是 engine → kernel**：模块刻意不依赖 `:core:agent-engine` / `:core:tool-registry` / `:core:llm-adapter`。

### 4.2 单一裁决点与 hint-only

`AlignmentCheck` 只产 `IntentConsistencyHint`；终态与拒绝原因只由执行器 `final_reason_code`（`ReasonCode` 封闭枚举，作者恒为 `EXECUTOR`）唯一裁决。内核循环里只有「工具不在 selected」与「参数不合 schema」会改变候选集；能力 / 渠道 / 槽位由装配与 OCC 裁决，同意由唯一账本裁决。

### 4.3 续跑的真源与 run_id

续跑沿用同一 `run_id`（重放 ≠ 重做，真正重做需新 run_id，M-24）。三权威源：TaskJournal + 全量 trace + `pruned_hash`；working memory 重建标 `reconstructed`（M-22）。

### 4.4 两个权限门的合一规则（R4）

现状：DCP 的 `confirm_token`（HMAC、绑定 diff 指纹、5 分钟窗）与 `CommandPermissionGate`（自由文本 shell 命令）两条门。合一裁决：
1. **结构化意图（DCP intents）** 走 DCP 的 `confirm_token`，`ConsentLedger` 只登记 `consent_id`（`issuer = PlanGraph_user_confirm` 或 `MCP_per_call`），不另起弹窗；
2. **自由文本命令** 必须 `ArgvRenderer` 化成结构化意图后再走第 1 条；不能结构化的（管道 / 元字符）走 `CommandPermissionGate`，且同样把结果写进同一本账；
3. 两条门都不得绕过 `ToolAggregator`：内核只发 `Action`，执行端在 PRE_DISPATCH 校验 `assembly.selected` + `receipt_id` + 账本。
落地映射：`ErrorTaxonomy.DCP` 把 DCP 的 11 个结果码归并到 `CauseCode`（`STALE_CONFIRM_TOKEN → STALE_CHECKPOINT`、`DENIED_BY_USER → CONSENT_DENIED` 等），`fallbackToolId` 与失败分解因此只有一张输入表。

**引擎侧落地（PR #996）**：规则 1 的 DCP 结构化意图走既有 `confirm_token` 链（`DeviceIntentGate` / `DeviceOpsExecutor`，未改）；规则 2 的自由文本命令仍走 `CommandPermissionGate`，但两条门的用户答复现在写进**同一本账**（`UnifiedConsentLedger`）；DCP 结果码经 `DcpResultCodes` / `ReasonCodeBridge` 进入统一错误表（分类器 2b 步 + 内核派发端口回执）；规则 3 的 PRE_DISPATCH 装配校验由 `EngineToolDispatcher`（§6.2）承担。

### 4.5 常量与上界

`RkConstants` 是 S / N / P / M 四组的单一来源；自环上界（重采样 ≤ 1、刷新 ≤ 1、修复 3 / 12、候选 ≤ 2、子 agent ≤ 2）来自常量而不是模型输出（G14）。工程类常量（phantom 并发、有界重启 N/M/K、parity 窗、补丁链深、soak、四线淘汰阈值）**仍留白**（00 §7 第 9 件），本模块不越权定稿。

---

## 5. 与 RK-Spec K1–K16 的对应

| K | 交付 | 模块位置 | 机器验收 |
|---|---|---|---|
| K1 | StateBelief / GoalDelta 生成器 | `grounding/Grounder` | 证据四类白名单、置信三档、`belief_hash` 稳定 |
| K2 | TerminalSpec + TerminalVerdict | `verdict/TerminalSpec` | 五种终态全覆盖、`reason_code` 枚举 |
| K3 | AlignmentCheck + ACA | `align/AlignmentCheck` | 六判据确定性、hint-only |
| K4 | SGC-Loop 主循环 | `loop/SgcKernel` + `KernelSteps` | A2-14 顺序、Q-05 / Q-06 / N-09 |
| K5 | StateGraph / subgoals / 导航门 | `grounding/StateGraph`、`NavigationVerdict` | 回退锚点可定位 |
| K6 | CognitiveContext | `context/ContextCurator` | 剪枝留 hash、`notes_mode` 恒增量、约束永不剪 |
| K7 | ExecutableProcedure | `context/ExecutableProcedure` | 三态、依赖交集失效、`contains_code=false` |
| K9 | ModelCallContract + StreamAccumulator + ProviderCapabilities | `contract/ModelContract`、`stream/*`、`model/ModelSupport` | Q-01 四例 |
| K10 | PlanDeltaValidator + 四级降级 | `plan/*` | Q-02 五类畸形 |
| K11 | InitialGroundSnapshot + TTL | `grounding/StateBelief`（`InitialGroundSnapshot`）、`SgcKernel.begin` | Q-03：取不到即 GROUND_STALE |
| K12 | DeliveryTransaction | `verdict/DeliveryTransaction` | 越界 diff REJECT、前像回滚 |
| K13 | RunLifecycle + RunEvent | `contract/RunEvent` | 五类外部事件用例 |
| K14 | ResumeBundle + 六不变量 + receipt 幂等 | `contract/ResumeBundle`、`journal/*` | Q-07：重问模型 0、副作用重发 0 |
| K15 | ConsentLedger / RepairBudget / EvidencePrecedence | `align/ConsentBook`、`repair/*`、`evidence/*` | Q-08 / Q-09 / Q-11 |
| K16 | 编译期枚举钩子 | `hooks/KernelHooks` | PRE_VERDICT 阻断未跑验证器的完成 |

---

## 6. 宿主接入清单（产品层义务，内核不内置文案与 UI）

- 实现 `KernelPorts` 的五个端口：`ModelGateway`（流式 SSE 原文）、`ToolDispatcher`（经聚合层）、`AssemblyRefresher`（整表重装配）、`GroundingPort`（只读快照）、可选 `GoalVerifierPort`；——引擎侧实现见 §6.2；
- 注入 `KernelSettings`：时钟、id、执行器身份、渠道 / 变体、澄清策略与超时；
- 只消费 `KernelEvent` 渲染 UI；澄清经 `KernelControl.submitClarification`，取消经 `KernelControl.cancel`，外部事件经 `submitEvent`；
- 持久化：`JournalStore`（`FileJournalStore` 已提供 fsync JSONL）、`BlobStore`、`MemoryPort`；
- 现有引擎接入点：`ApexAgentEngine.additionalSystemContext` / `patchConfig` 继续由 engine 侧管理；内核通过 `CognitiveContext.planNotes`（增量 delta）接收等价注入，模式层不得 fork 主循环（R8）；
- **运行器已接线（§6.3）**：`AgentConfig.kernelLoopEnabled`（默认关）开启时 `execute` 分流到内核，事件经 `KernelEventMapper` 回到既有 `AgentEvent` 流 —— UI / ViewModel / 记忆零改动。

### 6.1 既有引擎侧的桥接（`core/agent-engine/engine/kernel/`，PR #991）

接入方向 engine → kernel 的第一条实线：`:core:agent-engine` 依赖 `:core:mcode-kernel`，只新增桥接、不改主循环。

| 桥 | 做什么 | 不做什么 |
|---|---|---|
| `KernelEventMapper` | `KernelEvent` → 既有 `AgentEvent`（`ActionsEmitted` → `ToolCallStart`（callId = receipt_id）；`ObservationReceived` → `ToolCallComplete`（按 receipt_id 回填工具名）；`PlanAccepted` → `PlanGenerated`；`ClarificationRequested` → `UserInputRequired(CHOICE / CONFIRMATION)`；`Completed` / `Cancelled` / `Failed` → `Complete` / `Aborted` / `Error`） | 不改契约字段；usage 缺失时不编造 `UsageUpdated`；文案不含档位名 |
| `KernelEventBridge.toExecutionPlan` | `PlanDelta` → `ExecutionPlan`（候选动作 → PlanStep，需同意的动作 → HIGH 风险） | 不推断未声明的步骤 |
| `ReasonCodeBridge` | `ToolErrorCode` / `FailureClass` ↔ `CauseCode`；`RecoveryRoute` → `RecoveryAction`；`ReasonCode` → `UnifiedError`（A3-2 映射不削表；fallback 只在 `fallbackEligible` 时保留） | 不发明新分类；查不到落 `CODE_ERROR` 并保留原码 |

既有 UI 因此可以直接消费内核事件流（ADR-60 的产品层解释落点），`FailureClassifier` / `RecoveryPlanner` 的消费者拿到的是同一张错误表。

### 6.2 宿主端口的引擎侧实现（`core/agent-engine/engine/kernel/`，PR #995）

§6 清单第 1 条的落地：`SgcKernel` 现在可以用既有引擎的 ModelRuntime / ToolRegistry / ToolExecutor 跑起来（`EngineKernelHost.newRun()` → `KernelRunBundle.ports/settings` → `SgcKernel.run`）。
接入方向不变（engine → kernel）；**不改主循环、不改 AgentConfig**，是否启用内核仍由特性开关 / 运行器决定（下一部分）。

| 组件 | 做什么 | 关键裁决 |
|---|---|---|
| `KernelRunScope` | 每 run 的宿主侧共享作用域：登记装配 / 接地摘要 / 回执转写，持有 `BlobStore` | 内核的 `ModelRequest` 是引用布局（assembly_id / snapshot_id / `blob://`），网关解析引用所需的对象正是其它端口**自己生产**的；端口被内核单协程顺序调用，登记无竞态，不依赖事件流收集时序 |
| `EngineModelGateway` | 引用 → 消息（system 协议 + 用户查询 + 转写回合）；`plan_delta` schema 作为**第一个工具**下发（内核只从 `plan_delta` 调用参数读 PlanDelta）；`LlmStreamChunk` → OpenAI 形态 chunk；调用结束登记助手回合 | llm-adapter 没有原始帧出口，网关**不伪造字段**：没有的字段不出现，`finish_reason` 只在 `[DONE]` 时补 `stop`；引用字段（run_id / step / plan_epoch / assembly_id / ground_snapshot_ref）逐字写进提示词（L2 校验 `plan_epoch`）；接地缺失写「none. Do not assume device state」而非编造 |
| `EngineToolDispatcher` | 执行端最后两道门（装配成员 + 快照版本 B1）→ `executeStream` → `Observation`；全量输出进 blob（`blob://obs-<receipt_id>`） | 成败规则与 `EngineToolExecution` 同一（exitCode 优先，否则流错误 / `Error` 前缀）；失败原因码只用执行器 6 个原子码（`ReasonCodeBridge.toReasonCode`），`error_kind` 取结构化码枚举名；协程取消上抛（N-09），工具 `cancelled` 是结果不重放 |
| `EngineAssemblyRefresher` | 引擎工具计划（`EngineToolPlanner.buildToolPlan`：CORE 优先 + 会话激活 + 强制 / 允许集）→ `ToolDescriptor` → `ToolAggregatorPlanner.assemble`（≤ P-12） | **稳定 assembly_id**（选中集 + 各 hash 不变即原样返回）；**plan_epoch 不自增**（内核 device_epoch 只在 begin 取自初始装配，端口抬纪元会让每轮 L2 RESAMPLE）；角色授权不翻译成 `required_capabilities`（避免双重门禁）；`contains_code` 暂恒 false。**调用约定**：宿主构造 `KernelRequest` 前必须 `refresh(null)` 取初始装配——内核循环顶只在快照变化 / 账本脏时才调端口 |
| `EngineGroundingPort` | 环境探针（`EnvironmentInfoProvider` / `PrivilegeInfoProvider` / `ConnectedServicesProvider`）→ `InitialGroundSnapshot` + blob 摘要 | 无探针时摘要写「telemetry=none」，仍是真源（装配事实），不让模型想象设备 |
| `EngineGoalVerifierPort` | 既有 LLM 验收器 `GoalVerifier` → 第三级终态 | 工作报告 = 转写；无可验收工作 → `achieved=false`；验收器异常 → `achieved=null`（内核记 undetermined，不伪造通过） |
| `EngineTerminalSpec` / `EngineKernelHost` | 开放式任务的终态规格（零断言 → 完成与否由第三级 GoalVerifier 裁决；预算自 `AgentConfig.maxIterations` 派生）；每 run 端口束工厂 | 没有 GoalVerifier 时首个成功回执即 SUCCESS（内核三级终态语义），所以多步任务必须接 `EngineGoalVerifierPort` |

验证（`core/agent-engine` 测试，JUnit4 + `runTest` + 手写 fake）：网关 chunk 重编码 / 提示词引用字段 / 转写回合 / 信封解析；派发端口成败与原因码表巡检（全码 `authoredBy(EXECUTOR)`）/ 取消上抛 / 装配外与陈旧快照拒发；装配稳定 id / 预算与激活优先 / MCP 命名空间 / 风险与副作用自元数据 / hash 不含描述；接地摘要；**金色路径端到端**——真实 `SgcKernel` + 假 LLM（`plan_delta` 调用）+ 假执行器 + GoalVerifier → `Completed(SUCCESS, GOAL_VERIFIER)`，回执全文在 blob、第二轮消息以 tool result 回到模型。

### 6.3 内核运行器 + 两门合一 + 统一错误表收口（`engine/kernel/EngineKernelRunner.kt` 等，PR #996）

| 组件 | 做什么 | 关键裁决 |
|---|---|---|
| `AgentConfig.kernelLoopEnabled`（默认 false） | K8 迁移开关：true 时 `ApexAgentEngine.execute` 分流到 `executeKernelLoop`；false = 既有 ReAct 循环**字节不变** | 产品默认口径仍走旧路径；是否切换由宿主 / 设置层决定 |
| `executeKernelLoop` | `EngineKernelHost.newRun()` → `SgcKernel.run` → `KernelEventMapper` → 既有 `AgentEvent` 流 | 不 fork 事件流：UI / ViewModel / 记忆沉淀（`onTaskFinish` / `onConversationTurn`）零改动；失败回执与 FAILED 终态置 `anyActionFailed` |
| 澄清桥 | 内核 `ClarificationRequested` → 复用引擎 `awaitUserInput`（#340 注册先行 + 5 分钟超时 + abort 收口），`beforeWait` 里发映射后的 `UserInputRequired`；答案回填 `KernelControl.submitClarification` | 超时 / 取消 → `skipped`（沉默绝不等于默许）；内核澄清超时比 UI 输入超时长 30s，宿主永远先收场 |
| 取消桥 | `abort()` → `KernelControl.cancel`（N-09：至多再跑 1 个原子动作）→ 内核 `Cancelled` → `Aborted` → finally 的 `Complete` 照常 | 优雅收尾而非协程截断，未派发动作零副作用 |
| 历史桥 | run 结束把内核转写（助手回合 + 回执）追加进 `conversationHistory`；先前历史以有界文本前情进内核 systemContext（R8 等价注入点） | 记忆沉淀 / 压缩门 / 跨轮上下文继续工作；本轮用户输入不重复（网关以 `scope.query` 单独成 User 消息） |
| `UnifiedConsentLedger`（§4.4 两门合一） | 会话级 append-only 同意账本：`CommandPermissionGate`（自由文本命令，规则 2）与 `DeviceIntentGate`（DCP 结构化意图，规则 1）的用户答复落**同一本账** | 会话放行查询按 issuer 隔离（命令文本与意图 id 的风险口径不串门）；`allow_once` 永不产生会话放行；deny 也是决策；账本只作记录与查询面，放行判定仍走各门自身逻辑（零回归） |
| DCP 结果码 → 统一错误表（§4.4 落地映射 + B2） | `DcpResultCodes`：从工具 JSON 输出提取 `"error":"<CODE>"`（只认 `ErrorTaxonomy.DCP` 已登记码）；`ReasonCodeBridge.toCause/toReasonCode(dcpCode)`；`FailureClassifier.classify` 的 2b 步；`EngineToolDispatcher` 把 DCP JSON 失败如实落败（旧的 `Error` 前缀 / exitCode 判定会误判成功） | 全表巡检 reason code 恒为执行器原子码；同意 / 陈旧 token / 渠道拒绝都非瞬时 —— 绝不进重试阶梯 |
| `RecoveryPlanner.buildUnifiedFailureNote`（B2 收口） | 引擎重试耗尽处（`retryAttempt > 1`）注入处置提示：`ToolFailure` → 结构化码 → DCP 码 → 启发式（与 classifier 同一优先级）→ `ReasonCodeBridge.toLegacy` → (FailureClass, RecoveryAction)，写明**处置路线** | A68.2 原始意图（重试耗尽 → 恢复提示）此前从未接线；legacy `buildRetryExhaustedNote` 原样保留 |

验证：运行器端到端（事件流 / 澄清往返 / 澄清超时不等于默许 / abort N-09 / 转写落历史 / 前情渲染 / 开关默认关）；账本（两门入账 / issuer 隔离 / 迟到 allow_session 防御 / 无账本零回归）；DCP（提取器边界 / 全表原因码 / 派发端口 JSON 失败 / 分类器不盲重试 / 恢复提示含 cause 与路线）。

---

## 7. 验证

- `:core:mcode-kernel:test`（CI `app-compile` 任务列表 + 对账清单已加入；`static-analysis` 增加 kotlinc 镜像编译）：契约夹具移植 + 内核协议 v2 + 各组件单测，全部 JUnit4 + `runTest` + 假钟，无 mock 框架。
- 夹具边界声明与 `mcode_contracts/README.md` 一致：这是契约畸形 / 协议一致性 / 重放确定性测试，不是提示注入测试（无 ASR / BU / UA，`ClosedLoopFixtureTest` 对 schema 键名做了 C1 静态复核）。

---

## 8. 本版新增的仓库规则（建议写进 AGENTS.md，待仓库主人合入）

1. **数字必须有脚本**：写进 docs / README / Spec 的工具数、测试数、CI 条数只能来自 `scripts/mcode_baseline.py`（R1）。
2. **装饰性 UI 不得决定编译器 / Compose 版本**（R5）：`gradle/libs.versions.toml` 的 Kotlin / BOM 版本变更不得以「vendored backdrop 需要」为理由；要么上游化补丁，要么去 vendored。
3. **内核模块接入方向**：engine → kernel 单向；`core/mcode-kernel` 禁止 import 任何既有引擎类型。
4. **schema 禁写档位键**：`mode / tier / deep_think / thinking_mode / thinking_level` 出现在任何持久化 schema 即红灯（INV-01，`Inv01Guard`）。

## 9. 留白与待拍板（本版不擅自定稿）

| 项 | 状态 |
|---|---|
| R2 Ubuntu / PRoot 退出主路径 | 建议升为 P0 已决；本 PR 未改终端路径 |
| R5 vendored 钉死工具链的 CI 检查 | 规则已写（§8），CI 脚本待 03 |
| R6 体积预算 / R8 解锁路径、rootfs 迁出 jniLibs | 不属内核，留白 |
| R7 OOM / 密钥轮换 / 混沌审计回归夹具 | 不属内核，留白 |
| R9 dsh-go 代码级对标 | 等仓库链接 |
| B4 不变量 1 的通道例外（Intent / tile / 通知操作是否经聚合层） | 待拍板 |
| 工程类常量（phantom / 重启 N-M-K / parity 窗 / 链深 / soak / 淘汰阈值） | 00 §7 第 9 件，留白 |
| 待拍板五件的默认值 | `RunBudget` 不分档、程序准入 3 次 / ≥ 2 run、K = 5、快速路径默认开、`ToolUsePolicy` 不引入——已作为 `RkConstants` / `KernelSettings` 默认值落地，可装配期覆盖 |
