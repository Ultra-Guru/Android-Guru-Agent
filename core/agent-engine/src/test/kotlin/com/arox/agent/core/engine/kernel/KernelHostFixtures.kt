package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.orchestrator.FakeLlmClient
import com.arox.agent.core.llm.runtime.SingleClientModelRuntime
import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.assembly.DescriptorOrigin
import com.arox.agent.core.mcode.assembly.DescriptorRisk
import com.arox.agent.core.mcode.assembly.ToolDescriptor
import com.arox.agent.core.mcode.contract.ModelLayout
import com.arox.agent.core.mcode.contract.ModelRequest
import com.arox.agent.core.mcode.contract.ParamsFingerprint
import com.arox.agent.core.mcode.contract.Purpose
import com.arox.agent.core.mcode.contract.ResponseContract
import com.arox.agent.core.mcode.contract.StrictSchema
import com.arox.agent.core.mcode.journal.ExecutorIdentity
import com.arox.agent.core.tools.ToolStreamEvent
import com.arox.agent.core.tools.ToolResultMeta
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** kernel 包测试共用夹具：手写内核契约对象，不用 mock 框架（与 KernelEventMapperTest 同风格）。 */
internal object KernelHostFixtures {
    val EXECUTOR = ExecutorIdentity(versionCode = 42, sha256 = "sha256:" + "a".repeat(64), slotGeneration = 1, protocolVersion = 1, capabilitySnapshotVersion = 1)

    fun schema(vararg props: String): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { props.forEach { p -> put(p, buildJsonObject { put("type", "string") }) } })
    }

    fun descriptor(id: String, risk: DescriptorRisk = DescriptorRisk.read, source: DescriptorOrigin = DescriptorOrigin.builtin(id, "1")): ToolDescriptor = ToolDescriptor(
        id = id,
        namespace = EngineToolNamespaces.of(id),
        source = source,
        capability = id,
        inputSchema = schema("path"),
        definitionHash = ToolDescriptor.computeDefinitionHash(id, EngineToolNamespaces.of(id), id, schema("path"), null, emptyList(), emptyList(), ToolDescriptor.SideEffect.none, emptyList()),
        sideEffect = ToolDescriptor.SideEffect.none,
        risk = risk,
    )

    fun assembly(vararg ids: String, assemblyId: String = "asm-t", epoch: Int = 0): AssemblyPlan = AssemblyPlan(
        assemblyId = assemblyId,
        selected = ids.toList(),
        capabilitySnapshotVersion = 1,
        channel = Channel.sideload,
        slotGeneration = 0,
        protocolVersion = 1,
        planEpoch = epoch,
        descriptors = ids.associateWith { descriptor(it) },
    )

    fun request(
        callId: String = "mc-1",
        step: Int = 1,
        purpose: Purpose = Purpose.PRIMARY,
        envelopes: List<String> = emptyList(),
        assemblyRef: String = "asm-t",
        epoch: Int = 0,
        groundRef: String = "none",
    ): ModelRequest = ModelRequest(
        callId = callId,
        runId = "run-1",
        step = step,
        purpose = purpose,
        provider = "fake",
        layout = ModelLayout(
            assemblyRef = assemblyRef,
            planEpoch = epoch,
            groundSnapshotRef = groundRef,
            cognitiveContextRef = "cx-1",
            planDeltaSchemaRef = RkJson.PLAN_DELTA_SCHEMA_REF,
            dataEnvelopes = envelopes,
        ),
        paramsFingerprint = ParamsFingerprint(toolsHash = "sha256:tools"),
        responseContract = ResponseContract(strictSchema = StrictSchema.OFF, streaming = true),
    )

    fun runtime(vararg responses: FakeLlmClient.ScriptedResponse) = SingleClientModelRuntime(FakeLlmClient(responses.toList()))

    fun complete(output: String, exitCode: Int? = 0, errorKind: String? = null) =
        ToolStreamEvent.Complete(output, ToolResultMeta(exitCode = exitCode, errorKind = errorKind))
}

/** 带显式元数据的工具桩（风险 / 注解 / 来源可控；执行永远成功，测试里真正执行走 FakeToolExecutor）。 */
internal data class MetaTool(
    override val id: String,
    override val description: String = "description of $id",
    override val parametersSchema: String = "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}},\"required\":[\"path\"]}",
    override val metadata: com.arox.agent.core.tools.ToolMetadata,
) : com.arox.agent.core.tools.AgentTool {
    override val name: String get() = id
    override suspend fun execute(arguments: String): String = "ok"
}
