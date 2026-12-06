package com.arox.agent.core.mcode.verdict

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.assembly.ToolDescriptor
import com.arox.agent.core.mcode.contract.DataEnvelope
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.grounding.StateBelief
import kotlinx.serialization.json.JsonPrimitive

/**
 * 六命名验证器（Spec 01 §3.2 两层钩子 + 卷02 §13.3 验证器编排 + 六层能力归位）。
 *
 * 每层恰好一个验证器、名字固定（`validate.*`），由 [ValidatorRegistry] 按 `validator_set` 取子集。
 * 验证器只做程序化判定并产出 [ValidatorOutcome]：结果只是 `assertion_results` 的证据，
 * 内核如何消费验证结果不改变验证器本身（01 §3.2 原约束保留）；验证失败结构化喂回 Observation，
 * 禁止无界重试。验证器永远不读模型自述（公理 G2 / ADR-54）。
 *
 * 输入是只读事实包 [ValidatorInput]：各验证器只取自己那一层需要的字段，缺失即失败并把缺失字段写进 detail。
 */
enum class CapabilityLayer(val label: String) {
    L0("evidence"),
    L1("interaction"),
    L2("execution"),
    L3("knowledge"),
    L4("boundary"),
    L5("memory"),
}

/** 一次验证的事实包：信念、终态规格与各层事实（不需要的层对应字段为 null）。 */
data class ValidatorInput(
    val belief: StateBelief,
    val spec: TerminalSpec,
    val observation: Observation? = null,
    val descriptor: ToolDescriptor? = null,
    val envelope: DataEnvelope? = null,
    val mcp: McpBindingFacts? = null,
    val consolidation: ConsolidationFacts? = null,
    val skillManifest: SkillManifestFacts? = null,
)

/** L4 边界层：MCP 绑定事实（句柄随 run 失效，P-16 / M-23）。 */
data class McpBindingFacts(
    val serverId: String,
    val expectedDefinitionHash: String,
    val actualDefinitionHash: String,
    val handleExpiresAtMs: Long? = null,
    val nowMs: Long = 0,
    val allowedCapabilities: List<String> = emptyList(),
    val toolCapabilities: List<String> = emptyList(),
)

/** L3 知识层：技能清单事实（schema 版本、工具声明、脚本与渠道、签名）。 */
data class SkillManifestFacts(
    val schemaVersion: String,
    val id: String,
    val name: String,
    val version: String,
    val tools: List<String>,
    val containsScripts: Boolean = false,
    val channel: Channel = Channel.sideload,
    val signed: Boolean = false,
)

/** L5 记忆层：固化事实（只有终态验证过的轨迹才允许固化，M-02 / M-09）。 */
data class ConsolidationFacts(
    val runId: String,
    val verdict: Verdict,
    val validatorsPassed: Boolean,
    val receiptsPresent: Boolean,
    val traceRef: String?,
)

/** 命名验证器接口：名字 + 所属层 + 一次程序化验证。 */
interface NamedValidator {
    val name: String
    val layer: CapabilityLayer

    suspend fun verify(input: ValidatorInput): ValidatorOutcome
}

/** 六个验证器的公共骨架：固定名字与层，统一 pass / fail 结果的构造（不对外暴露除 [NamedValidator] 以外的行为）。 */
abstract class LayerValidator(override val name: String, override val layer: CapabilityLayer) : NamedValidator {
    protected fun pass(detail: String? = null): ValidatorOutcome = ValidatorOutcome(verifier = name, passed = true, detail = detail)

    protected fun fail(detail: String): ValidatorOutcome = ValidatorOutcome(verifier = name, passed = false, detail = detail)
}

/**
 * L0 `validate.data_envelope`：数据来源标注的完整性（Spec 01 §4.3）。
 *
 * - envelope 缺失 → 失败；
 * - `source / schema / fetched_at` 必须齐备；
 * - `sha256` 必须等于 body 规范形（[RkJson.canonical]）的 `sha256:<hex>`，或 body 为字符串字面量时等于该字符串原文的哈希。
 * 失败 detail 逐项列出缺失 / 不匹配的字段名。
 */
class DataEnvelopeValidator : LayerValidator(NAME, CapabilityLayer.L0) {

    override suspend fun verify(input: ValidatorInput): ValidatorOutcome {
        val envelope = input.envelope ?: return fail("envelope missing")
        val problems = mutableListOf<String>()
        if (envelope.source.isBlank()) problems += "source blank"
        if (envelope.schema.isBlank()) problems += "schema missing"
        if (envelope.fetchedAt <= 0) problems += "fetched_at missing"
        if (!hashMatches(envelope)) {
            problems += "sha256 mismatch (expected ${RkJson.hashRef(RkJson.canonical(envelope.body))}, got ${envelope.sha256})"
        }
        return if (problems.isEmpty()) {
            pass("envelope ${envelope.sourceId} of ${envelope.source} integrity verified")
        } else {
            fail(problems.joinToString("; "))
        }
    }

    private fun hashMatches(envelope: DataEnvelope): Boolean {
        val canonical = RkJson.canonical(envelope.body)
        if (envelope.sha256 == RkJson.hashRef(canonical) || envelope.sha256 == RkJson.sha256Hex(canonical)) return true
        val body = envelope.body as? JsonPrimitive ?: return false
        if (!body.isString) return false
        return envelope.sha256 == RkJson.hashRef(body.content) || envelope.sha256 == RkJson.sha256Hex(body.content)
    }

    companion object {
        const val NAME: String = "validate.data_envelope"
    }
}

/**
 * L1 `validate.page_state`：页面状态断言（卷02 §4.2 状态接地）。
 *
 * 评估 spec 中每条 `verifier` 为空或等于本验证器名的 required 断言：取 `belief.assertionValue(key)` 交给
 * [StateAssertion.evaluate]；证据缺失一律不通过（不猜、不让模型补）。全部通过才 pass。
 */
class PageStateValidator : LayerValidator(NAME, CapabilityLayer.L1) {

    override suspend fun verify(input: ValidatorInput): ValidatorOutcome {
        val applicable = input.spec.requiredAssertions().filter { it.verifier == null || it.verifier == name }
        val failed = applicable.filter { !it.evaluate(input.belief.assertionValue(it.key)) }
        if (failed.isEmpty()) {
            return pass("${applicable.size} required assertion(s) satisfied by StateBelief ${input.belief.stateBeliefId}")
        }
        return fail(failed.joinToString("; ") { a ->
            val observed = input.belief.assertionValue(a.key)
            "assertion ${a.key}: " + (observed?.let { "observed=$it" } ?: "evidence missing")
        })
    }

    companion object {
        const val NAME: String = "validate.page_state"
    }
}

/**
 * L2 `validate.aci`：ACI 执行回执（Spec 01 §3.2 结构化 ACI，verify 即 oracle）。
 *
 * - Observation 缺失或 `ok=false` → 失败；
 * - `exit_code` 必须为 0 或缺省；
 * - 描述符 `verify` 列表非空时，每个命名验证器都必须在 `validator_results` 里有 `passed=true` 的回执。
 */
class AciExecutionValidator : LayerValidator(NAME, CapabilityLayer.L2) {

    override suspend fun verify(input: ValidatorInput): ValidatorOutcome {
        val observation = input.observation ?: return fail("observation missing")
        if (!observation.ok) return fail("observation.ok=false (final_reason_code=${observation.finalReasonCode})")
        val exitCode = observation.exitCode
        if (exitCode != null && exitCode != 0) return fail("exit_code=$exitCode")
        val required = input.descriptor?.verify.orEmpty()
        val missing = required.filter { verifier -> observation.validatorResults.none { it.verifier == verifier } }
        if (missing.isNotEmpty()) return fail("missing verifier receipts: ${missing.joinToString()}")
        val failing = required.filter { verifier -> observation.validatorResults.any { it.verifier == verifier && !it.passed } }
        if (failing.isNotEmpty()) return fail("verifier failed: ${failing.joinToString()}")
        return pass("exit_code=${exitCode ?: 0}, ${required.size} named verifier receipt(s) passed")
    }

    companion object {
        const val NAME: String = "validate.aci"
    }
}

/**
 * L3 `validate.skill_manifest`：技能清单门禁（M-12 play 渠道资源白名单 + 签名要求）。
 *
 * - schema 版本必须是 `mcode-skill-v1`（兼容 `apex-skill-v1`）；
 * - `id / name / version` 非空，`tools` 非空；
 * - play 渠道不允许含脚本；
 * - 非 sideload 渠道必须签名。
 */
class SkillManifestValidator : LayerValidator(NAME, CapabilityLayer.L3) {

    override suspend fun verify(input: ValidatorInput): ValidatorOutcome {
        val manifest = input.skillManifest ?: return fail("skill_manifest missing")
        val problems = mutableListOf<String>()
        if (manifest.schemaVersion !in ACCEPTED_SCHEMA_VERSIONS) problems += "schema_version=${manifest.schemaVersion}"
        if (manifest.id.isBlank()) problems += "id blank"
        if (manifest.name.isBlank()) problems += "name blank"
        if (manifest.version.isBlank()) problems += "version blank"
        if (manifest.tools.isEmpty()) problems += "tools empty"
        if (manifest.containsScripts && manifest.channel == Channel.play) problems += "scripts not allowed in play channel"
        if (!manifest.signed && manifest.channel != Channel.sideload) {
            problems += "unsigned skill not allowed in ${manifest.channel} channel"
        }
        return if (problems.isEmpty()) {
            pass("skill ${manifest.id}@${manifest.version} manifest accepted on ${manifest.channel}")
        } else {
            fail(problems.joinToString("; "))
        }
    }

    companion object {
        const val NAME: String = "validate.skill_manifest"
        val ACCEPTED_SCHEMA_VERSIONS: Set<String> = setOf("mcode-skill-v1", "apex-skill-v1")
    }
}

/**
 * L4 `validate.mcp_binding`：MCP 绑定完整性（卷02 §10.3 definition_hash + 卷03 MCP 句柄随 run 失效）。
 *
 * - `expectedDefinitionHash == actualDefinitionHash`；
 * - 句柄未过期（`handleExpiresAtMs` 为空表示不过期，否则必须大于 `nowMs`）；
 * - `toolCapabilities ⊆ allowedCapabilities`。
 */
class McpBindingValidator : LayerValidator(NAME, CapabilityLayer.L4) {

    override suspend fun verify(input: ValidatorInput): ValidatorOutcome {
        val facts = input.mcp ?: return fail("mcp_binding facts missing")
        val problems = mutableListOf<String>()
        if (facts.expectedDefinitionHash != facts.actualDefinitionHash) {
            problems += "definition_hash mismatch (expected=${facts.expectedDefinitionHash}, actual=${facts.actualDefinitionHash})"
        }
        val expiresAt = facts.handleExpiresAtMs
        if (expiresAt != null && expiresAt <= facts.nowMs) {
            problems += "handle expired (handle_expires_at_ms=$expiresAt, now_ms=${facts.nowMs})"
        }
        val disallowed = facts.toolCapabilities.filterNot { it in facts.allowedCapabilities }
        if (disallowed.isNotEmpty()) problems += "capabilities not allowed: ${disallowed.joinToString()}"
        return if (problems.isEmpty()) {
            pass("mcp server ${facts.serverId} binding verified (${facts.toolCapabilities.size} capability(ies))")
        } else {
            fail(problems.joinToString("; "))
        }
    }

    companion object {
        const val NAME: String = "validate.mcp_binding"
    }
}

/**
 * L5 `validate.consolidation`：固化门禁（M-02 经验层只追加轨迹；只有终态验证过的轨迹才允许固化）。
 *
 * 必须同时满足 `verdict == SUCCESS`、验证器全过、回执齐备。
 */
class ConsolidationValidator : LayerValidator(NAME, CapabilityLayer.L5) {

    override suspend fun verify(input: ValidatorInput): ValidatorOutcome {
        val facts = input.consolidation ?: return fail("consolidation facts missing")
        val problems = mutableListOf<String>()
        if (facts.verdict != Verdict.SUCCESS) problems += "verdict=${facts.verdict}"
        if (!facts.validatorsPassed) problems += "validators_passed=false"
        if (!facts.receiptsPresent) problems += "receipts missing"
        return if (problems.isEmpty()) {
            pass("run ${facts.runId} is terminal-verified and may be consolidated (trace_ref=${facts.traceRef})")
        } else {
            fail(problems.joinToString("; "))
        }
    }

    companion object {
        const val NAME: String = "validate.consolidation"
    }
}

/**
 * 验证器注册表：按名字 / 按 `validator_set` / 按层取用；名字唯一。
 * [defaults] 返回六层各一个的标准注册表。
 */
class ValidatorRegistry(validators: List<NamedValidator>) {

    val all: List<NamedValidator> = validators.toList()

    private val byNameMap: Map<String, NamedValidator>

    init {
        val map = LinkedHashMap<String, NamedValidator>()
        for (validator in all) {
            require(validator.name !in map) { "duplicate validator name: ${validator.name}" }
            map[validator.name] = validator
        }
        byNameMap = map
    }

    val names: List<String> get() = all.map { it.name }

    fun byName(name: String): NamedValidator? = byNameMap[name]

    /** 按 `validator_set` 顺序取子集（去重；未注册的名字被跳过，用 [missingFrom] 单独核对）。 */
    fun forSet(names: List<String>): List<NamedValidator> = names.distinct().mapNotNull { byNameMap[it] }

    fun forLayer(layer: CapabilityLayer): List<NamedValidator> = all.filter { it.layer == layer }

    fun missingFrom(names: List<String>): List<String> = names.distinct().filterNot { it in byNameMap }

    companion object {
        fun defaults(): ValidatorRegistry = ValidatorRegistry(
            listOf(
                DataEnvelopeValidator(),
                PageStateValidator(),
                AciExecutionValidator(),
                SkillManifestValidator(),
                McpBindingValidator(),
                ConsolidationValidator(),
            ),
        )
    }
}
