package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.orchestrator.FailureClassifier
import com.arox.agent.core.engine.orchestrator.FailureClass
import com.arox.agent.core.engine.orchestrator.ToolFailure
import com.arox.agent.core.mcode.assembly.CapabilitySnapshot
import com.arox.agent.core.mcode.contract.Action
import com.arox.agent.core.mcode.contract.ActionBatch
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.loop.ToolDispatcher
import com.arox.agent.core.mcode.repair.ErrorSignature
import com.arox.agent.core.mcode.verdict.ReasonCode
import com.arox.agent.core.tools.ToolErrorCode
import com.arox.agent.core.tools.ToolExecutor
import com.arox.agent.core.tools.ToolStreamEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.collect

/**
 * `ToolDispatcher` 的引擎侧实现（Spec 2.2 修订 §4.4 规则 3 + §6 宿主接入清单第 1 条）。
 *
 * 内核每次只下发**一个** Action（KernelSteps 逐条派发，回执顺序 = 动作顺序）；本端口：
 * 1. 执行端最后两道门：Action 必须命中本 run 的装配（`assembly.selected`），调用携带的快照版本必须等于
 *    下发时的版本（B1 乐观并发：内核已查一次，执行端再查一次，杜绝「调用前 refresh」窗口）；
 * 2. 经既有 [ToolExecutor.executeStream] 执行（ToolExecutionGate / 限流 / 熔断 / schema 校验都在那条链上）；
 * 3. 回执 [Observation]：成败判定与 `EngineToolExecution` 同一规则（有 exitCode 看 exitCode，否则看流错误与
 *    `Error` 前缀）；失败原因码只用执行器 6 个原子码（[ReasonCodeBridge.toReasonCode]），`error_kind` 取结构化码的
 *    枚举名（与内核 `CAPABILITY_LOST` / `NO_RECEIPT` 同一大写口径），没有结构化码时保留执行器 meta 或异常类名；
 * 4. 全量输出进 [KernelRunScope.blob]（`output_ref = blob://obs-<receipt_id>`），回执与转写只带摘录（大 payload 不内联）。
 *
 * 取消语义（N-09）：协程取消原样上抛（内核据此停止派发后续动作）；工具自己返回 `cancelled` 是一种**结果**，
 * 落 PRECONDITION_FAILED + `error_kind=CANCELLED`，内核的恢复路线不会重放它。
 */
class EngineToolDispatcher(
    private val executor: ToolExecutor,
    private val scope: KernelRunScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val excerptBudget: Int = DEFAULT_EXCERPT_BUDGET,
    private val classifier: FailureClassifier = FailureClassifier(),
) : ToolDispatcher {

    override suspend fun dispatch(batch: ActionBatch, snapshot: CapabilitySnapshot): List<Observation> =
        batch.actions.map { action -> executeOne(action, snapshot) }

    private suspend fun executeOne(action: Action, snapshot: CapabilitySnapshot): Observation {
        val started = clock()
        val assembly = scope.assembly(action.assemblyId)
        if (assembly != null && !assembly.isSelected(action.tool)) {
            return failure(action, started, ReasonCode.CAPABILITY_UNAVAILABLE, errorKind = "NOT_ASSEMBLED", detail = "tool '${action.tool}' is not in assembly.selected")
        }
        if (snapshot.snapshotVersion != action.capabilitySnapshotVersion) {
            return failure(
                action, started, ReasonCode.SLOT_STALE, errorKind = "CAPABILITY_SNAPSHOT_MISMATCH",
                detail = "call=${action.capabilitySnapshotVersion} device=${snapshot.snapshotVersion}",
            )
        }
        val streamed = StringBuilder()
        var complete: ToolStreamEvent.Complete? = null
        var streamError: String? = null
        try {
            executor.executeStream(action.tool, action.args.toString()).collect { event ->
                when (event) {
                    is ToolStreamEvent.Output -> streamed.append(event.chunk)
                    is ToolStreamEvent.Progress -> Unit
                    is ToolStreamEvent.Complete -> complete = event
                    is ToolStreamEvent.Error -> streamError = event.message
                }
            }
        } catch (e: TimeoutCancellationException) {
            return failure(action, started, ReasonCode.TIMEOUT, errorKind = ToolErrorCode.TIMEOUT.name, detail = e.message)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val reason = reasonForLegacyClass(classifier.classify(ToolFailure(action.tool, action.receiptId, t.message ?: t.javaClass.simpleName, false, t)))
            return failure(action, started, reason, errorKind = t.javaClass.simpleName, detail = t.message)
        }
        val full = complete?.output?.takeIf { it.isNotBlank() } ?: streamed.toString()
        val meta = complete?.meta
        val exit = meta?.exitCode
        // DCP 结构化失败（§4.4）：JSON 输出携带统一表内的 "error":"<CODE>" ——
        // 旧的 Error 前缀 / exitCode 判定会把这种失败当成功，回执必须如实落败。
        val dcpCode = if (streamError == null) DcpResultCodes.errorOf(full) else null
        val success = when {
            streamError != null -> false
            dcpCode != null -> false
            exit != null -> exit == 0
            else -> !full.startsWith("Error")
        }
        val outputRef = "blob://obs-${action.receiptId}"
        scope.blob.put(outputRef, full.toByteArray(Charsets.UTF_8))
        val excerpt = full.take(excerptBudget)
        val duration = clock() - started
        if (success) {
            scope.recordObservation(action.receiptId, action.tool, ok = true, exitCode = exit ?: 0, errorKind = meta?.errorKind, excerpt = excerpt)
            return Observation(
                ok = true,
                exitCode = exit ?: 0,
                durationMs = duration,
                receiptId = action.receiptId,
                finalReasonCode = ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED,
                errorKind = meta?.errorKind,
                outputRef = outputRef,
            )
        }
        val errorText = streamError ?: full
        val structured = classifier.structuredErrorCode(ToolFailure(action.tool, action.receiptId, errorText, false, null))
        val reason = when {
            structured != null -> ReasonCodeBridge.toReasonCode(structured)
            dcpCode != null -> ReasonCodeBridge.toReasonCode(dcpCode)
            exit != null && exit != 0 -> ReasonCode.PRECONDITION_FAILED
            else -> reasonForLegacyClass(classifier.classify(ToolFailure(action.tool, action.receiptId, errorText, false, null)))
        }
        val errorKind = structured?.name ?: dcpCode ?: meta?.errorKind ?: if (exit != null) "NONZERO_EXIT" else ToolErrorCode.EXECUTION_FAILED.name
        val excerpted = errorText.take(excerptBudget)
        scope.recordObservation(action.receiptId, action.tool, ok = false, exitCode = exit, errorKind = errorKind, excerpt = excerpted)
        return Observation.failure(
            receiptId = action.receiptId,
            reasonCode = reason,
            durationMs = duration,
            exitCode = exit,
            errorKind = errorKind,
            errorSignature = ErrorSignature.normalize(errorKind, excerpted),
            stderrExcerpt = excerpted,
        )
    }

    private fun failure(action: Action, started: Long, reason: ReasonCode, errorKind: String, detail: String?): Observation {
        val excerpt = detail?.take(excerptBudget)
        scope.recordObservation(action.receiptId, action.tool, ok = false, exitCode = null, errorKind = errorKind, excerpt = excerpt ?: "")
        return Observation.failure(
            receiptId = action.receiptId,
            reasonCode = reason,
            durationMs = clock() - started,
            errorKind = errorKind,
            errorSignature = ErrorSignature.normalize(errorKind, excerpt),
            stderrExcerpt = excerpt,
        )
    }

    companion object {
        const val DEFAULT_EXCERPT_BUDGET: Int = 2_000

        /** 既有四类 FailureClass → 执行器原子码（TIMEOUT / PERMISSION 有专属码；TRANSIENT / FATAL 都是「前置条件不满足」）。 */
        internal fun reasonForLegacyClass(failure: FailureClass): ReasonCode = when (failure) {
            FailureClass.TIMEOUT -> ReasonCode.TIMEOUT
            FailureClass.PERMISSION -> ReasonCode.CONSENT_REQUIRED
            FailureClass.TRANSIENT, FailureClass.FATAL -> ReasonCode.PRECONDITION_FAILED
        }
    }
}
