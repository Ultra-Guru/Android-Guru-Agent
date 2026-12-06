package com.arox.agent.core.engine.kernel

import com.arox.agent.core.llm.LlmMessage
import com.arox.agent.core.llm.LlmStreamChunk
import com.arox.agent.core.llm.ToolCall
import com.arox.agent.core.llm.ToolDefinition
import com.arox.agent.core.llm.Usage
import com.arox.agent.core.llm.runtime.LlmRequestContext
import com.arox.agent.core.llm.runtime.ModelRuntime
import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.contract.ModelRequest
import com.arox.agent.core.mcode.contract.Purpose
import com.arox.agent.core.mcode.loop.ModelGateway
import com.arox.agent.core.mcode.stream.AdapterProfile
import com.arox.agent.core.mcode.stream.StreamAccumulator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `ModelGateway` 的引擎侧实现（Spec 2.2 修订 §6 宿主接入清单第 1 条；接入方向 engine → kernel，R8）。
 *
 * 内核只给**引用布局**（[ModelRequest.layout]：assembly_id / plan_epoch / snapshot_id / `blob://` 数据信封），
 * 不把 Observation 拼成自由文本（A2-9 / M-04）。本网关是引用 → 模型消息的唯一解析处：
 * 1. 装配、接地摘要、回执转写都从同一 run 的 [KernelRunScope] 取（端口顺序调用，无竞态）；
 * 2. `plan_delta_schema_ref` 解析为内核随模块发布的 schema，并以 **`plan_delta` 工具**下发——内核只从
 *    `plan_delta` 调用的参数里读 PlanDelta（文本块里的 JSON 只是兜底），所以这是模型行动的唯一通道；
 * 3. 经 [ModelRuntime.chatStream] 发起流式调用，把 `LlmStreamChunk` 重新编码成 AdapterProfile
 *    （OpenAI 形态）的 chunk 交给内核累积器——llm-adapter 没有原始帧出口，这里**不伪造**任何字段：
 *    没有的字段就不出现，`finish_reason` 缺失只在 `[DONE]` 时补 `stop`；
 * 4. 调用结束后把已装配的工具调用登记进转写，下一轮回执以该调用的 tool result 回到模型。
 *
 * 不做的事：不调用真实工具（那是 [EngineToolDispatcher]）、不解释 Observation 成败、不编造 usage。
 * 失败（网络 / 鉴权 / 限流）原样抛出，由内核记 IPC_PARTIAL 并走降级阶梯。
 */
class EngineModelGateway(
    private val runtime: ModelRuntime,
    private val scope: KernelRunScope,
    private val providerName: String = DEFAULT_PROVIDER,
    private val profile: AdapterProfile = AdapterProfile.openAiLike(),
    private val requestContext: (ModelRequest) -> LlmRequestContext = ::defaultContext,
    private val prompt: KernelPromptRenderer = DefaultKernelPrompt,
    private val planDeltaSchema: JsonObject = PlanDeltaSchema.forToolDefinition(),
    private val excerptBudget: Int = DEFAULT_EXCERPT_BUDGET,
    /** 模型叙述出口（正文 / 思考分片 → 宿主 UI 事件）；null = 丢弃叙述（纯内核测试）。 */
    private val narrative: EngineNarrativeSink? = null,
) : ModelGateway {

    override val provider: String get() = providerName

    override fun stream(request: ModelRequest): Flow<JsonObject> = flow {
        val envelopes = resolveEnvelopes(request.layout.dataEnvelopes)
        val assembly = scope.assembly(request.layout.assemblyRef) ?: scope.assembly
        val messages = buildMessages(request, assembly, envelopes)
        val accumulator = StreamAccumulator(profile)
        val content = StringBuilder()
        runtime.chatStream(
            context = requestContext(request),
            messages = messages,
            tools = toolDefinitions(assembly),
            temperature = -1f,
            maxTokens = -1,
        ).collect { chunk ->
            val encoded = encodeChunk(chunk) ?: return@collect
            accumulator.feed(encoded)
            chunk.content?.let {
                content.append(it)
                narrative?.onDelta(thinking = false, delta = it)
            }
            chunk.reasoningContent?.let { narrative?.onDelta(thinking = true, delta = it) }
            emit(encoded)
        }
        accumulator.close(streamEnd = true)
        scope.recordAssistantCall(request.callId, content.toString(), accumulator.result().toolCalls)
    }

    /** `data_envelopes` 里的 `blob://` 引用 → 文本（repair 信封是验证器错误数组）。解析不到的信封不编造，原样引用。 */
    private suspend fun resolveEnvelopes(refs: List<String>): List<String> =
        refs.map { ref -> scope.blob.get(ref)?.decodeToString() ?: ref }

    internal fun toolDefinitions(assembly: AssemblyPlan?): List<ToolDefinition> {
        val descriptors = assembly?.descriptors.orEmpty()
        val selected = assembly?.selected.orEmpty().mapNotNull { id ->
            descriptors[id]?.let { d ->
                ToolDefinition(name = d.id, description = scope.descriptionOf(d.id) ?: d.capability, parameters = d.inputSchema.toString())
            }
        }
        return listOf(ToolDefinition(name = PLAN_DELTA_TOOL_NAME, description = PLAN_DELTA_DESCRIPTION, parameters = planDeltaSchema.toString())) + selected
    }

    internal fun buildMessages(request: ModelRequest, assembly: AssemblyPlan?, envelopes: List<String>): List<LlmMessage> {
        val out = mutableListOf<LlmMessage>(
            LlmMessage.System(prompt.render(request, scope, assembly, envelopes)),
            LlmMessage.User(scope.query),
        )
        for (turn in scope.transcript()) {
            val calls = turn.toolCalls
            if (calls.isEmpty()) {
                if (turn.content.isNotBlank()) out += LlmMessage.Assistant(turn.content)
                continue
            }
            val ids = uniqueCallIds(turn)
            out += LlmMessage.Assistant(
                content = turn.content,
                toolCalls = calls.mapIndexed { i, call -> ToolCall(id = ids[i], name = call.name, arguments = call.arguments.toString(), index = call.index) },
            )
            calls.forEachIndexed { i, call ->
                val body = if (i == 0) renderObservations(turn.observations, request.step) else REFUSED_DIRECT_CALL
                out += LlmMessage.ToolResult(toolCallId = ids[i], content = body)
            }
        }
        return out
    }

    /** tool_call id 缺失或重复时按回合 call_id 派生，保证同一消息里 tool_call id 唯一（provider 校验要求）。 */
    private fun uniqueCallIds(turn: ScopeTurnSnapshot): List<String> {
        val seen = HashMap<String, Int>()
        return turn.toolCalls.mapIndexed { i, call ->
            val base = call.id?.takeIf { it.isNotBlank() } ?: "${turn.callId}-$i"
            val n = seen[base] ?: 0
            seen[base] = n + 1
            if (n == 0) base else "$base-$n"
        }
    }

    private fun renderObservations(observations: List<ScopeObservation>, step: Int): String {
        if (observations.isEmpty()) return NO_OBSERVATIONS
        return buildString {
            append("Observations after step ").append(step).append(" (").append(observations.size).append(" receipt(s)):")
            for (o in observations) {
                append("\n--- receipt ").append(o.receiptId).append(" | tool ").append(o.tool)
                if (o.ok) append(" | ok | exit=").append(o.exitCode ?: 0) else {
                    append(" | FAILED | reason=").append(o.errorKind ?: "UNKNOWN")
                    o.exitCode?.let { append(" | exit=").append(it) }
                }
                val excerpt = o.excerpt.trim()
                if (excerpt.isNotEmpty()) append('\n').append(excerpt.take(excerptBudget).let { if (excerpt.length > excerptBudget) "$it…" else it })
            }
        }
    }

    companion object {
        const val PLAN_DELTA_TOOL_NAME: String = "plan_delta"
        const val DEFAULT_PROVIDER: String = "engine"
        const val DEFAULT_EXCERPT_BUDGET: Int = 1_200
        private const val FINISH_STOP = "stop"
        private const val REFUSED_DIRECT_CALL = "not executed: only plan_delta calls are honored; submit candidate_actions through plan_delta"
        private const val NO_OBSERVATIONS = "No actions were executed for this plan (it may have failed validation or contained no candidates). Re-submit a corrected plan_delta."

        val PLAN_DELTA_DESCRIPTION: String = (
            "Submit one plan delta for the current step. This is the ONLY way to act: do not call other tools directly. " +
                "Copy the reference fields (run_id, step, plan_epoch, assembly_id, ground_snapshot_ref) exactly as given in the system prompt. " +
                "candidate_actions[].tool_id must be one of the assembled tool ids and args must match that tool's schema."
            )

        /** Purpose → 既有运行时上下文（主调用 / 修复 / 子代理走 reasoning；摘要 / 压缩走 summary；验证解释走 fast）。 */
        fun defaultContext(request: ModelRequest): LlmRequestContext {
            val step = request.step.toString()
            return when (request.purpose) {
                Purpose.SUMMARIZE, Purpose.COMPACT -> LlmRequestContext.summary(REASON_SUMMARY, request.runId, step)
                Purpose.VERIFY_EXPLAIN -> LlmRequestContext.fast(REASON_VERIFY, request.runId, step)
                else -> LlmRequestContext.reasoning(REASON_DELIBERATE, request.runId, step)
            }
        }

        private const val REASON_DELIBERATE = "kernel_deliberate"
        private const val REASON_SUMMARY = "kernel_summarize"
        private const val REASON_VERIFY = "kernel_verify_explain"

        /** `LlmStreamChunk` → OpenAI 形态 chunk（字段只来自 AdapterProfile.openAiLike 读到的路径）。无可编码内容返回 null。 */
        internal fun encodeChunk(chunk: LlmStreamChunk): JsonObject? {
            val toolCalls = chunk.toolCalls
            val hasDelta = chunk.content != null || chunk.reasoningContent != null || toolCalls.isNotEmpty()
            val hasFinish = chunk.isFinish || chunk.finishReason != null
            val usage = chunk.usage
            if (!hasDelta && !hasFinish && usage == null) return null
            return buildJsonObject {
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("delta", buildJsonObject {
                            chunk.content?.let { put("content", it) }
                            chunk.reasoningContent?.let { put("thinking", it) }
                            if (toolCalls.isNotEmpty()) put("tool_calls", JsonArray(toolCalls.mapIndexed(::encodeToolCallFragment)))
                        })
                        if (hasFinish) put("finish_reason", chunk.finishReason ?: FINISH_STOP)
                    })
                })
                if (usage != null) put("usage", encodeUsage(usage))
            }
        }

        private fun encodeToolCallFragment(position: Int, call: ToolCall): JsonObject = buildJsonObject {
            put("index", if (call.index >= 0) call.index else position)
            call.id?.takeIf { it.isNotBlank() }?.let { put("id", it) }
            put("function", buildJsonObject {
                call.name.takeIf { it.isNotBlank() }?.let { put("name", it) }
                if (call.arguments.isNotEmpty()) put("arguments", call.arguments)
            })
        }

        private fun encodeUsage(usage: Usage): JsonObject = buildJsonObject {
            put("prompt_tokens", usage.promptTokens)
            put("completion_tokens", usage.completionTokens)
            put("total_tokens", usage.totalTokens)
            put("prompt_tokens_details", buildJsonObject { put("cached_tokens", usage.cachedTokens) })
        }
    }
}

/** 系统提示词渲染器（宿主可按语言 / 角色替换；内核不内置文案，ADR-60）。 */
fun interface KernelPromptRenderer {
    fun render(request: ModelRequest, scope: KernelRunScope, assembly: AssemblyPlan?, envelopes: List<String>): String
}

/**
 * 默认协议提示词（英文，与既有引擎提示词一致）。引用字段**逐字给出**：内核 L2 会校验
 * `plan_epoch == assembly.plan_epoch`，`tool_id ∈ assembly.selected`；接地快照缺失时明确告诉模型
 * 不要假设设备状态（GROUND_STALE 语义），而不是编造一份。
 */
object DefaultKernelPrompt : KernelPromptRenderer {
    private const val DESCRIPTION_BUDGET = 240

    override fun render(request: ModelRequest, scope: KernelRunScope, assembly: AssemblyPlan?, envelopes: List<String>): String = buildString {
        appendLine("You are the reasoning core of an on-device agent. You never execute anything yourself.")
        appendLine("Every reply MUST be exactly one call to the `${EngineModelGateway.PLAN_DELTA_TOOL_NAME}` tool whose arguments validate against its schema.")
        appendLine("The result of your plan comes back to you as the tool result of that call; never invent observations.")
        appendLine()
        appendLine("## User request")
        appendLine(scope.query)
        appendLine()
        appendLine("## Reference fields for this call (copy exactly)")
        appendLine("- run_id: ${request.runId}")
        appendLine("- step: ${request.step}")
        appendLine("- plan_epoch: ${request.layout.planEpoch}")
        appendLine("- assembly_id: ${request.layout.assemblyRef}")
        appendLine("- ground_snapshot_ref: ${request.layout.groundSnapshotRef}")
        appendLine()
        append("## Ground snapshot: ")
        val ground = scope.groundSummary(request.layout.groundSnapshotRef)
        if (ground == null) appendLine("none. Do not assume device state; prefer a read-only action first.") else appendLine(ground)
        appendLine()
        appendLine("## Assembled capabilities (${assembly?.selected?.size ?: 0}; full schemas are in the tool definitions)")
        val descriptors = assembly?.descriptors.orEmpty()
        for (id in assembly?.selected.orEmpty()) {
            val d = descriptors[id] ?: continue
            val desc = scope.descriptionOf(id) ?: d.capability
            append("- ").append(id).append(" — ").append(desc.take(DESCRIPTION_BUDGET)).appendLine()
        }
        if (assembly == null || assembly.selected.isEmpty()) appendLine("(none assembled: submit an empty candidate_actions list and explain in intent)")
        request.layout.cognitiveContextRef?.let {
            appendLine()
            appendLine("## Cognitive context")
            appendLine("- context_id: ").append(it)
        }
        if (envelopes.isNotEmpty()) {
            appendLine()
            appendLine("## Validator feedback on your previous plan (fix every item)")
            envelopes.forEach { appendLine(it) }
        }
        if (scope.systemContext.isNotBlank()) {
            appendLine()
            appendLine("## Additional host context")
            appendLine(scope.systemContext)
        }
    }
}

/** `plan_delta` schema（随 `:core:mcode-kernel` 资源发布）→ 可作为 tool parameters 下发的形态。 */
object PlanDeltaSchema {
    const val RESOURCE: String = "rk/schemas/plan_delta.schema.json"
    private val STRIPPED = setOf("\$schema", "\$id", "title")

    /** 剥掉 `$schema` / `$id` / `title`（provider 的 tool 校验器不认），保留 `$defs`（`candidate_actions` 经 `$ref` 引用）。 */
    fun forToolDefinition(classLoader: ClassLoader = PlanDeltaSchema::class.java.classLoader!!): JsonObject {
        val text = classLoader.getResourceAsStream(RESOURCE)?.readBytes()?.decodeToString()
            ?: error("missing classpath resource $RESOURCE (mcode-kernel resources)")
        return JsonObject(RkJson.parseObject(text).filterKeys { it !in STRIPPED })
    }
}
