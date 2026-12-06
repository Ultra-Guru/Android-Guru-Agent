package com.arox.agent.core.mcode.model

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.contract.ModelCallRecord
import com.arox.agent.core.mcode.contract.ModelRequest
import com.arox.agent.core.mcode.contract.StrictSchema
import com.arox.agent.core.mcode.stream.AdapterProfile
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 模型调用记录簿（卷02 A2-17）：一次网关调用 = 一条 [ModelCallRecord]；
 * 重放命中 `request_fingerprint` 即返回缓存——**绝不重问模型**（A4-7 不变量 3）。
 * 框架自身调用（REPAIR / COMPACT / SUMMARIZE / SUBAGENT / VERIFY_EXPLAIN）各自独立成记录，不与 PRIMARY 混算。
 */
class ModelCallRecorder {
    private val records = mutableListOf<ModelCallRecord>()
    private val byFingerprint = HashMap<String, ModelCallRecord>()

    val count: Int get() = records.size

    fun all(): List<ModelCallRecord> = records.toList()

    fun findByFingerprint(fingerprint: String): ModelCallRecord? = byFingerprint[fingerprint]

    fun record(record: ModelCallRecord): ModelCallRecord {
        records += record
        byFingerprint.putIfAbsent(record.requestFingerprint, record)
        return record
    }

    fun countByPurpose(purpose: com.arox.agent.core.mcode.contract.Purpose): Int = records.count { it.purpose == purpose }

    companion object {
        /** `request_fingerprint = sha256(model + messages_hash + tools_hash + params)`。本内核不传 messages（只传引用），以布局引用代替。 */
        fun fingerprint(request: ModelRequest): String {
            val canonical = RkJson.canonical(
                buildJsonObject {
                    put("model", request.modelActualId ?: "")
                    put("layout", RkJson.strict.encodeToJsonElement(com.arox.agent.core.mcode.contract.ModelLayout.serializer(), request.layout))
                    put("tools_hash", request.paramsFingerprint.toolsHash)
                    put("params", RkJson.strict.encodeToJsonElement(com.arox.agent.core.mcode.contract.ParamsFingerprint.serializer(), request.paramsFingerprint))
                    put("response_contract", RkJson.strict.encodeToJsonElement(com.arox.agent.core.mcode.contract.ResponseContract.serializer(), request.responseContract))
                },
            )
            return RkJson.hashRef(canonical)
        }
    }
}

/** provider 能力档案的键：按 `(provider, model, endpoint 版本)` 缓存并带 TTL（ADR-33）。 */
data class ProviderKey(val provider: String, val model: String, val endpointVersion: String)

/**
 * 一次能力协商结果：字段名映射（AdapterProfile）、strict 是否协商成功、是否流式、thinking 是否透传。
 * 档案由本地 golden SSE 录制与一次性探测产出；适配层变更必须同步更新录制，未更新不得合入。
 */
data class ProviderCapabilityProfile(
    val key: ProviderKey,
    val adapter: AdapterProfile,
    val strictSchema: StrictSchema,
    val streaming: Boolean,
    val thinkingPassthrough: Boolean,
    val probedAt: Long,
    val ttlMs: Long,
    val probeInteractions: Int = 0,
) {
    fun expired(now: Long): Boolean = ttlMs > 0 && now - probedAt > ttlMs
}

class ProviderCapabilities(private val constants: RkConstants = RkConstants.DEFAULT) {
    private val profiles = HashMap<ProviderKey, ProviderCapabilityProfile>()

    fun put(profile: ProviderCapabilityProfile) {
        require(profile.probeInteractions <= constants.probeMaxInteractions) { "probe interactions exceed P-08" }
        profiles[profile.key] = profile
    }

    fun get(key: ProviderKey, now: Long): ProviderCapabilityProfile? = profiles[key]?.takeUnless { it.expired(now) }

    fun getOrNegotiate(key: ProviderKey, now: Long, negotiate: () -> ProviderCapabilityProfile): ProviderCapabilityProfile =
        get(key, now) ?: negotiate().also { put(it) }

    fun size(): Int = profiles.size

    companion object {
        /** 默认协商：strict 关闭、流式开、thinking 透传开、字段名走 OpenAI 兼容档（内核不硬编码，由 profile 提供）。 */
        fun defaultProfile(key: ProviderKey, now: Long, ttlMs: Long, adapter: AdapterProfile = AdapterProfile.openAiLike()) =
            ProviderCapabilityProfile(key, adapter, StrictSchema.OFF, streaming = true, thinkingPassthrough = true, probedAt = now, ttlMs = ttlMs)
    }
}
