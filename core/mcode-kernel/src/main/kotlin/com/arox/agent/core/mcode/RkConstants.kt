package com.arox.agent.core.mcode

/**
 * RK-Spec 1.2.1 常量表（单一来源）。
 *
 * 四组常量全部来自卷02 §15 / A2-7 / A2-18（S、N 组）、卷03 §13 / A3-10（P 组）、卷04 §12 / A4-9（M 组）。
 * 每项只定义一次，其余代码一律引用这里；任何自环（重采样 / 刷新重装配 / 修复循环）的上界
 * 都必须来自本表而不是模型输出（公理 G14）。
 *
 * 常量是「默认值 + 可覆盖」的数据对象而不是散落的 `const val`：宿主可以按渠道装配一份
 * [RkConstants]（例如 enterprise 渠道放宽墙钟），但覆盖只能发生在装配期，运行中不可改写。
 *
 * 明确留白（00 §7 第 9 件，本表不越权定稿）：phantom 并发上限、有界重启 N/M/K、
 * parity 观察窗、补丁链深、soak 时长、四线淘汰阈值——它们不属于内核，留给工程常量。
 */
data class RkConstants(
    // ── S 组：内核主干（卷02 §15 + A2-7）─────────────────────────────────────────
    /** S-01 单次 run 迭代上限。 */
    val maxSteps: Int = 40,
    /** S-02 provider 调用上限（含框架自身调用：重采样 / 压缩摘要 / 终态解释 / 子 agent）。 */
    val maxProviderCalls: Int = 24,
    /** S-03 / S-17 重复 `(screen_signature, action_signature)` 的观察窗 W。 */
    val driftWindow: Int = 5,
    /** S-04 CognitiveContext 条目容量（超过触发剪枝）。 */
    val maxContextItems: Int = 64,
    /** S-05 单次 run 墙钟上限（15 分钟）。 */
    val maxWallMs: Long = 900_000L,
    /** S-06 归因定长（ReflectionNote.statement 上限，字符数）。 */
    val reflectionMaxChars: Int = 160,
    /** S-07 快速路径周期性校验点：每 N 步强制一次完整推理。 */
    val deliberateEvery: Int = 5,
    /** S-08 ToT 有界候选上限；默认 1。 */
    val exploreCandidatesMax: Int = 2,
    val exploreCandidatesDefault: Int = 1,
    /** S-09 ExecutableProcedure 准入次数 N（验证器通过次数）。 */
    val procedureMinVerified: Int = 3,
    /** S-10 StateGraph 节点规模上限。 */
    val stateGraphMaxNodes: Int = 128,
    /** S-11 ACA `FIX_ARGS` 参数纠正次数。 */
    val acaFixArgsMax: Int = 1,
    /** S-12 `low` 置信断言必须二次结构化确认才进 StateBelief。 */
    val lowConfidenceRecheck: Boolean = true,
    /** S-13 默认要求导航到达判定。 */
    val navigationGateDefault: Boolean = true,
    /** S-14 只读子 agent 上限（默认 0）。 */
    val subagentMax: Int = 2,
    val subagentDefault: Int = 0,
    /** S-15 / S-22 快照变化只把「依赖集合 ∩ 变更集合 ≠ ∅」的程序置 stale。 */
    val procedureSnapshotStrict: Boolean = true,
    /** S-16 RunBudget 作用域：只写审计。 */
    val budgetReportScope: String = "audit_only",
    /** S-18 无 `allows_backtrack_to` 标注的 milestone 回退即判漂移。 */
    val milestoneBacktrackPolicy: String = "explicit_allows_backtrack_to",
    /** S-19 AlignmentCheck 输出只是 hint，不得终止流程。 */
    val alignmentOutputType: String = "hint_only",
    /** S-20 `final_reason_code` 作者只能是执行器。 */
    val reasonCodeAuthor: String = "executor_only",
    /** S-21 reflection 计数器作用域是 run_id：续跑不重置、重放不回退。 */
    val reflectionCounterScope: String = "run_id",
    /** S-23 usage 缺失记 null 且 `usage_complete=false`，不估算不补零。 */
    val usageNullPolicy: String = "null+usage_complete=false",
    // ── N 组：1.2 闭环（卷02 A2-18）────────────────────────────────────────────
    /** N-01 初始 / 重取接地快照的新鲜度窗口。 */
    val groundSnapshotTtlMs: Long = 1_500L,
    /** N-02 L1/L2 失败的有界重采样次数。 */
    val resampleMaxPerCall: Int = 1,
    /** N-03 四级降级阶梯级数（不可由模型自选）。 */
    val degradeLevels: Int = 4,
    /** N-04 同 error_signature 连续失败上限。 */
    val repairMaxPerSignature: Int = 3,
    /** N-05 总修复次数上限。 */
    val repairMaxTotal: Int = 12,
    /** N-06 单次写操作弹窗数硬验收。 */
    val consentPopupPerWrite: Int = 1,
    /** N-07 一次性授权过期窗口。 */
    val consentOneShotTtlMs: Long = 60_000L,
    /** N-08 冷启动「上次做到哪」恢复显示上限。 */
    val checkpointResumeMaxMs: Long = 2_000L,
    /** N-09 CANCEL 之后至多再跑的原子动作数。 */
    val cancelMaxAtomicActions: Int = 1,
    /** N-10 澄清轮次上限，超限转 ask_user 终态。 */
    val clarifyMaxRounds: Int = 2,
    /** N-11 RunEvent 环形缓冲峰值（KiB）。 */
    val eventLogRingKib: Int = 512,
    /** N-12 receipt_id 幂等作用域：`run_id + node + attempt`。 */
    val receiptIdempotencyScope: String = "run_id+node+attempt",
    /** N-14 循环顶刷新重装配的有界重试。 */
    val refreshReassembleMax: Int = 1,
    // ── P 组：感知与执行（卷03 §13 + A3-10）────────────────────────────────────
    /** P-01 主感知通道探活超时。 */
    val perceptionHeartbeatMs: Long = 1_500L,
    /** P-02 等待界面稳定上限。 */
    val waitSettledTimeoutMs: Long = 3_000L,
    /** P-03 连续稳定帧数。 */
    val waitSettledStableFrames: Int = 2,
    /** P-04 语义寻址失败后重取树次数。 */
    val semanticTargetRetry: Int = 1,
    /** P-05 原始坐标兜底次数，失败即重新 Ground。 */
    val coordFallbackMax: Int = 1,
    /** P-06 数据面定长帧（远低于 Binder 1MB 共享缓冲）。 */
    val ipcFrameBytes: Int = 262_144,
    /** P-07 部分失败不静默重试整批。 */
    val ipcPartialRetry: Int = 0,
    /** P-08 工具行为档案探测上限。 */
    val probeMaxInteractions: Int = 3,
    /** P-09 能力探测档案 TTL（秒）。 */
    val capabilityProfileTtlS: Long = 86_400L,
    /** P-10 批次校验点间隔。 */
    val batchCheckpointEvery: Int = 2,
    /** P-11 执行器侧交互 FSM 重试上限（可被 03 §10 工程常量覆盖）。 */
    val executorFsmRetryOnce: Int = 1,
    /** P-12 单次装配 `selected` 上限。 */
    val selectedDescriptorMax: Int = 20,
    /** P-16 / M-23 MCP 句柄作用域为 run。 */
    val mcpHandleScope: String = "run_only",
    // ── M 组：记忆与上下文（卷04 §12 + A4-9）───────────────────────────────────
    /** M-01 working memory 不跨 run。 */
    val workingScope: String = "run_only",
    /** M-02 经验层只追加轨迹，不固化规则。 */
    val experientialPersist: String = "trace_only",
    /** M-03 跨会话抽象默认关。 */
    val crossSessionAbstract: String = "off",
    /** M-04 / A4-1 plan_notes 只允许增量 delta，禁止全量重写。 */
    val planNotesMode: String = "incremental_delta",
    /** M-05 策展决策用确定性规则，不用 LLM。 */
    val curatorMode: String = "deterministic_rules",
    /** M-06 最近观察窗口 K（效率轴参数，不是档位）。 */
    val recentObservationsK: Int = 5,
    /** M-07 单次记忆检索上限。 */
    val recallMaxItems: Int = 8,
    /** M-09 程序升格至少跨的 run 数。 */
    val procedureMinDistinctRuns: Int = 2,
    /** M-10 视觉别名过期天数。 */
    val aliasTtlDays: Int = 30,
    /** M-11 跨会话合并需要用户或发布流水线确认。 */
    val mergeProposalRequires: String = "user_or_pipeline",
    /** M-12 play 渠道技能资源白名单。 */
    val skillResourcePlayAllowlist: Set<String> = setOf("text", "json", "image", "config", "dag"),
    /** M-14 剪枝必须留 hash 保证回放。 */
    val prunedHashRequired: Boolean = true,
    /** M-15 plan_notes.feedback 的来源白名单。 */
    val feedbackSourceAllowlist: Set<String> = setOf("execution_receipt", "terminal_verdict", "reason_code"),
    /** M-21 续跑权威源白名单。 */
    val resumeAuthoritativeSources: Set<String> = setOf("journal", "trace", "pruned_hash"),
    /** M-22 重建上下文必须标 reconstructed。 */
    val reconstructedContextMarker: Boolean = true,
    /** M-24 重放不等于重做；真正重做需新 run_id。 */
    val replayRedoPolicy: String = "new_run_id_required",
) {
    companion object {
        val DEFAULT = RkConstants()

        /** S-20 的机器判定：reason_code 作者只能是执行器。 */
        const val REASON_CODE_AUTHOR_EXECUTOR: String = "executor"

        /** 双 APK 配对更新的版本矩阵宽度：主 APK 与执行器相差不得超过 1 个主版本。 */
        const val PAIRING_MATRIX_WIDTH: Int = 1
    }

    init {
        require(maxSteps > 0) { "maxSteps must be positive" }
        require(maxProviderCalls > 0) { "maxProviderCalls must be positive" }
        require(driftWindow > 0) { "driftWindow must be positive" }
        require(maxContextItems > 0) { "maxContextItems must be positive" }
        require(maxWallMs > 0) { "maxWallMs must be positive" }
        require(reflectionMaxChars > 0) { "reflectionMaxChars must be positive" }
        require(deliberateEvery > 0) { "deliberateEvery must be positive" }
        require(exploreCandidatesMax in 1..2) { "exploreCandidatesMax is hard-capped at 2 (ADR-43)" }
        require(exploreCandidatesDefault in 1..exploreCandidatesMax) { "exploreCandidatesDefault out of range" }
        require(acaFixArgsMax == 1) { "acaFixArgsMax is exactly 1 (S-11)" }
        require(subagentMax in 0..2) { "subagentMax is hard-capped at 2 (ADR-05 / INV-06)" }
        require(subagentDefault in 0..subagentMax) { "subagentDefault out of range" }
        require(resampleMaxPerCall == 1) { "resampleMaxPerCall is exactly 1 (N-02 / ADR-50)" }
        require(consentPopupPerWrite == 1) { "consentPopupPerWrite is exactly 1 (N-06 / Q-11)" }
        require(cancelMaxAtomicActions <= 1) { "cancelMaxAtomicActions must be <= 1 (N-09)" }
        require(repairMaxPerSignature > 0 && repairMaxTotal >= repairMaxPerSignature) { "repair budget inconsistent" }
        require(budgetReportScope == "audit_only") { "RunBudget may only be written to audit (S-16 / ADR-43)" }
        require(usageNullPolicy == "null+usage_complete=false") { "usage null policy is fixed (S-23 / INV-05)" }
        require(reflectionCounterScope == "run_id") { "reflection counter scope is fixed (S-21)" }
        require(reasonCodeAuthor == "executor_only") { "reason code author is fixed (S-20)" }
    }
}
