package com.arox.agent.core.mcode.memory

import com.arox.agent.core.mcode.verdict.Verdict
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * MemoryContract（卷04 §3 + Spec 2.2 修订 B3/P1：补 L5 契约，与其它五层对等）。
 *
 * 记忆操作不是内核私有隐式方法，而是经聚合层装配的 `memory.*` 描述符（§3.1）：内核只持意图与端口，
 * 不直连 Room / DataStore。检索键 = (functional_key, intent_key, aci_version, variant, device_tier)；
 * 截图 hash / UI 指纹 / 坐标 / VT100 / DOM 序号禁止作为主键（§2.2）。跨会话固化只走显式可审计的
 * merge_proposal（M-11），且只有终态程序化 SUCCESS + 验证器通过 + 回执在场 + 版本 pin 在场才可巩固。
 */

/** 七个 `memory.*` 描述符 id（§3.1 表）。 */
object MemoryDescriptors {
    const val NAMESPACE_PREFIX: String = "mcode.local.memory."
    const val RECALL: String = "mcode.local.memory.recall"
    const val APPEND_TRACE: String = "mcode.local.memory.append_trace"
    const val APPEND_NOTE: String = "mcode.local.memory.append_note"
    const val INVALIDATE: String = "mcode.local.memory.invalidate"
    const val PIN_CONSTRAINT: String = "mcode.local.memory.pin_constraint"
    const val MERGE_PROPOSAL: String = "mcode.local.memory.merge_proposal"
    const val READ_CARRY: String = "mcode.local.memory.read_carry"

    val ALL: Set<String> = setOf(RECALL, APPEND_TRACE, APPEND_NOTE, INVALIDATE, PIN_CONSTRAINT, MERGE_PROPOSAL, READ_CARRY)

    /** 只有 merge_proposal 需要能力位（user_consent）；其余只读或任务内。 */
    fun requiredCapabilities(descriptorId: String): List<String> =
        if (descriptorId == MERGE_PROPOSAL) listOf("user_consent") else emptyList()

    fun isMemoryDescriptor(descriptorId: String): Boolean = descriptorId in ALL
}

/** 检索粒度（§3.3）：fact 补 StateBelief 缺失断言；episode 失败归因；procedure 快速路径。不是思考档位。 */
@Serializable
enum class RecallGranularity { fact, episode, procedure }

/**
 * recall 请求。`max_items` 闭区间 1..32（M-07 默认 8）；`functional_key` 必须是合法主键（§2.2）。
 * `evidence_required=true` 时只返回带内容哈希（sha256）的条目——记忆条目必须可追溯到来源。
 */
@Serializable
data class RecallRequest(
    @SerialName("functional_key") val functionalKey: String,
    @SerialName("intent_key") val intentKey: String,
    @SerialName("aci_version") val aciVersion: String,
    val variant: String = "modern-exec",
    @SerialName("device_tier") val deviceTier: String = "default",
    val granularity: RecallGranularity,
    @SerialName("max_items") val maxItems: Int = 8,
    @SerialName("evidence_required") val evidenceRequired: Boolean = true,
    @SerialName("requested_by") val requestedBy: String? = null,
) {
    init {
        require(maxItems in 1..32) { "max_items must be within 1..32, got $maxItems" }
        require(RecallKeyRules.isLegalKey(functionalKey)) { "functional_key is not a legal memory key: $functionalKey" }
        require(intentKey.isNotBlank()) { "intent_key must not be blank" }
        require(aciVersion.isNotBlank()) { "aci_version must not be blank" }
    }
}

/** 一条记忆条目：key 必须是合法主键；value 结构化；sha256 是内容证据；expires_at 到期即失效（别名 TTL，M-10）。 */
@Serializable
data class MemoryItem(
    val key: String,
    val value: JsonElement,
    val source: String,
    @SerialName("fetched_at") val fetchedAt: Long,
    val sha256: String? = null,
    val granularity: RecallGranularity,
    @SerialName("expires_at") val expiresAt: Long? = null,
)

/** 版本 pin（§7.4 Marketplace 签名 / market.lock 同源）：巩固结果绑定到确定的三元组。 */
@Serializable
data class MemoryVersionPin(
    @SerialName("definition_hash") val definitionHash: String,
    @SerialName("market_lock") val marketLock: String,
    @SerialName("slot_generation") val slotGeneration: Int,
)

/**
 * 巩固输入。`verdict` 是内核终态；validators_passed / receipts_present 由内核从命名验证器与执行回执推导，
 * **永远不接受模型自述**。pin 为空表示没有可审计的版本锚，门直接拒绝。
 */
@Serializable
data class ConsolidationInput(
    @SerialName("run_id") val runId: String,
    val verdict: Verdict,
    @SerialName("validators_passed") val validatorsPassed: Boolean,
    @SerialName("receipts_present") val receiptsPresent: Boolean,
    @SerialName("trace_ref") val traceRef: String? = null,
    val pin: MemoryVersionPin? = null,
)

@Serializable
data class ConsolidationResult(
    val accepted: Boolean,
    val reason: String? = null,
)

/** 记忆端口：内核经聚合层装配的 memory.* 描述符在此落形；宿主提供实现，测试与默认用 [InMemoryMemoryPort]。 */
interface MemoryPort {
    suspend fun recall(request: RecallRequest): List<MemoryItem>

    suspend fun consolidate(input: ConsolidationInput): ConsolidationResult
}

/**
 * 巩固门（§7.4 / M-11）：只有终态 SUCCESS 且验证器通过且回执在场且版本 pin 在场才 accepted。
 * 拒绝原因是封闭的短码（按判定顺序取第一项），便于 trace 与 CI 断言；不从模型自评产生任何输入。
 */
object ConsolidationGate {
    const val REASON_VERDICT_NOT_SUCCESS: String = "verdict_not_success"
    const val REASON_VALIDATORS_NOT_PASSED: String = "validators_not_passed"
    const val REASON_RECEIPTS_MISSING: String = "receipts_missing"
    const val REASON_PIN_MISSING: String = "version_pin_missing"

    fun eligible(input: ConsolidationInput): ConsolidationResult = when {
        input.verdict != Verdict.SUCCESS -> ConsolidationResult(false, "${REASON_VERDICT_NOT_SUCCESS}:${input.verdict}")
        !input.validatorsPassed -> ConsolidationResult(false, REASON_VALIDATORS_NOT_PASSED)
        !input.receiptsPresent -> ConsolidationResult(false, REASON_RECEIPTS_MISSING)
        input.pin == null -> ConsolidationResult(false, REASON_PIN_MISSING)
        else -> ConsolidationResult(true, null)
    }
}

/**
 * 检索键规则（§2.2）：禁止作为主键的是截图 hash / UI 指纹 / 坐标 / VT100 屏幕文本 / DOM 序号；
 * 允许的视觉别名只能作为 functional_key 的 alias，带 app_version 与过期时间。
 */
object RecallKeyRules {
    val FORBIDDEN_KEY_PREFIXES: Set<String> = setOf("screenshot:", "ui:", "coord:", "vt100:", "dom:")

    /** 命中的禁止前缀（大小写不敏感），合法返回 null。 */
    fun forbiddenPrefix(key: String): String? {
        val normalized = key.trim().lowercase()
        return FORBIDDEN_KEY_PREFIXES.firstOrNull { normalized.startsWith(it) }
    }

    fun isLegalKey(key: String): Boolean = key.isNotBlank() && forbiddenPrefix(key) == null
}

/**
 * 内存实现：按 key 存取 + TTL 过期（注入时钟），供测试与内核循环默认装配。
 * recall 匹配规则：key 等于 functional_key，或以其为前缀（后接 '.' 或 '/'）；再按 granularity 过滤；
 * evidence_required 时只返回带 sha256 的条目；按 fetched_at 新→旧、key 升序排序后取 max_items。
 * expires_at 为闭区间到期时刻：now >= expires_at 即失效（惰性淘汰，recall 与 size 都会清理）。
 */
class InMemoryMemoryPort(private val now: () -> Long = System::currentTimeMillis) : MemoryPort {

    private val store = LinkedHashMap<String, MemoryItem>()
    private val accepted = mutableListOf<ConsolidationInput>()
    private var rejectedCount: Int = 0

    /** 写入（同 key 覆盖）；key 必须是合法主键。 */
    fun put(item: MemoryItem): MemoryItem {
        require(RecallKeyRules.isLegalKey(item.key)) { "memory item key is not a legal primary key: ${item.key}" }
        store[item.key] = item
        return item
    }

    fun putAll(items: List<MemoryItem>): List<MemoryItem> = items.map(::put)

    fun get(key: String): MemoryItem? {
        purgeExpired()
        return store[key]
    }

    fun keys(): List<String> {
        purgeExpired()
        return store.keys.toList()
    }

    /** 未过期条目数（会先清理过期条目）。 */
    fun size(): Int {
        purgeExpired()
        return store.size
    }

    /** 清理过期条目，返回清理数。 */
    fun purgeExpired(): Int {
        val at = now()
        val expired = store.values.filter { isExpired(it, at) }.map { it.key }
        expired.forEach { store.remove(it) }
        return expired.size
    }

    /** 已被门接受的巩固输入（按顺序）。 */
    fun acceptedConsolidations(): List<ConsolidationInput> = accepted.toList()

    fun rejectedConsolidationCount(): Int = rejectedCount

    fun clear() {
        store.clear()
        accepted.clear()
        rejectedCount = 0
    }

    override suspend fun recall(request: RecallRequest): List<MemoryItem> {
        purgeExpired()
        return store.values
            .filter { matchesKey(it.key, request.functionalKey) }
            .filter { it.granularity == request.granularity }
            .filter { !request.evidenceRequired || it.sha256 != null }
            .sortedWith(compareByDescending<MemoryItem> { it.fetchedAt }.thenBy { it.key })
            .take(request.maxItems)
    }

    override suspend fun consolidate(input: ConsolidationInput): ConsolidationResult {
        val result = ConsolidationGate.eligible(input)
        if (result.accepted) accepted += input else rejectedCount += 1
        return result
    }

    private fun isExpired(item: MemoryItem, at: Long): Boolean = item.expiresAt != null && item.expiresAt <= at

    private fun matchesKey(itemKey: String, functionalKey: String): Boolean =
        itemKey == functionalKey || itemKey.startsWith("$functionalKey.") || itemKey.startsWith("$functionalKey/")
}
