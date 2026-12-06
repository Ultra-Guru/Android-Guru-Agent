package com.arox.agent.core.mcode.align

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.contract.ConsentEntry
import com.arox.agent.core.mcode.contract.ConsentLedger
import com.arox.agent.core.mcode.contract.ConsentScope
import com.arox.agent.core.mcode.contract.ConsentState

/** S4 Emit 前最后一次校验的结果（卷02 A2-16）：ttl 过期或 one_shot 已消费即回 Align。 */
enum class EmitConsent { OK, MISSING, EXPIRED, CONSUMED }

/**
 * ConsentBook（卷02 A2-16）：同意只有一本账。
 *
 * 签发 / 消费 / 过期 / 撤销全在这里，账本本体就是 [ConsentLedger]（字段与 `consent_ledger.schema.json` 逐字一致，
 * 不新增字段）；签发时刻与弹窗计数放在不序列化的旁表里，保证账本 schema 纯净。
 *
 * - 签发或复用：同一 `idempotency_key` 已有可用的 granted 条目 → 复用 `consent_id`，不弹第二次（N-06：单次写操作弹窗数 = 1）。
 *   已被拒绝 / 撤销的条目也原样返回（用户已经表态，同一写操作不再追问）；已过期或 one_shot 已消费的条目不复用——
 *   复用一个用不了的授权只会在 Emit 前再次被判 EXPIRED / CONSUMED，所以按新请求处理。
 * - 从旧账本恢复、没有签发时刻的条目，视为在首次 `request()` 调用的时刻签发（其余方法首次触达时也按当时钟补记，
 *   补记前不会被判过期）。TTL 为 0 表示永不过期。
 * - 本类不做线程同步：与内核循环一样限定在 run 的协程内使用。
 */
class ConsentBook(
    private var ledger: ConsentLedger,
    private val clock: () -> Long,
    private val constants: RkConstants = RkConstants.DEFAULT,
) {
    private val issuedAtByConsentId = HashMap<String, Long>()
    private val popupsByTool = HashMap<String, Int>()

    val state: ConsentLedger get() = ledger

    /**
     * 签发或复用。返回 (entry, isNewRequest)；isNewRequest 为 true 表示弹了一次新窗（[popupsFor] 加一）。
     * 新条目原样入账（state 由调用方给：自动批准的授权直接传 granted，待用户裁决的请求随后用 [grant] / [deny] 落定）。
     * `consent_id` 必须全新：它贯穿审计（ADR-35），不允许覆盖旧记录。
     */
    fun request(entry: ConsentEntry, now: Long = clock()): Pair<ConsentEntry, Boolean> {
        require(entry.consentId.isNotBlank()) { "consent_id must not be blank" }
        require(entry.requestId.isNotBlank()) { "request_id must not be blank" }
        for (existing in ledger.entries) issuedAtByConsentId.getOrPut(existing.consentId) { now }
        val sameKey = ledger.entries.firstOrNull { it.idempotencyKey == entry.idempotencyKey }
        if (sameKey != null && isReusable(sameKey, now)) return sameKey to false
        return issueNew(entry, now) to true
    }

    fun grant(consentId: String, now: Long = clock()): ConsentEntry? {
        val entry = find(consentId) ?: return null
        val granted = entry.copy(state = ConsentState.granted)
        issuedAtByConsentId[consentId] = now
        replace(granted)
        return granted
    }

    fun deny(consentId: String): ConsentEntry? {
        val entry = find(consentId) ?: return null
        return entry.copy(state = ConsentState.denied).also(::replace)
    }

    /** 撤销单条 → revoked（只动这一条；会话级「同类不再问」的批量失效用 [revokeAll]）。 */
    fun revoke(consentId: String): ConsentEntry? {
        val entry = find(consentId) ?: return null
        return entry.copy(state = ConsentState.revoked).also(::replace)
    }

    /** 按 request_id 批量撤销仍为 granted 的条目，返回撤销条数。 */
    fun revokeAll(requestIds: Set<String>): Int {
        val targets = ledger.entries.filter { it.requestId in requestIds && it.state == ConsentState.granted }
        for (entry in targets) replace(entry.copy(state = ConsentState.revoked))
        return targets.size
    }

    /**
     * 消费：one_shot 只能消费一次（第二次返回 false）；session 作用域不设 consumed、可重复通过。
     * 未授予 / 已过期 / 已消费均返回 false。
     */
    fun consume(consentId: String, now: Long = clock()): Boolean {
        val entry = find(consentId) ?: return false
        if (entry.state != ConsentState.granted) return false
        if (isExpired(entry, now)) {
            replace(entry.copy(state = ConsentState.expired))
            return false
        }
        if (entry.scope == ConsentScope.one_shot) {
            if (entry.consumed) return false
            replace(entry.copy(consumed = true))
        }
        return true
    }

    /** 该工具是否有任何 granted、未消费（或 session）、未过期的授权。 */
    fun isGranted(toolId: String, now: Long = clock()): Boolean =
        ledger.entries.any { it.toolIdOrNull() == toolId && isUsable(it, now) }

    /**
     * Emit 前校验：
     * - consentId 为空：有该工具的可用授权 → OK，否则 MISSING；
     * - consentId 查不到 / 不是该工具的 / 非 granted → MISSING；
     * - ttl 已过 → EXPIRED；one_shot 已消费 → CONSUMED；否则 OK。只读，不改账。
     */
    fun assertValidBeforeEmit(toolId: String, consentId: String?, now: Long = clock()): EmitConsent {
        if (consentId == null) return if (isGranted(toolId, now)) EmitConsent.OK else EmitConsent.MISSING
        val entry = find(consentId) ?: return EmitConsent.MISSING
        if (entry.toolIdOrNull() != toolId || entry.state != ConsentState.granted) return EmitConsent.MISSING
        if (isExpired(entry, now)) return EmitConsent.EXPIRED
        if (entry.scope == ConsentScope.one_shot && entry.consumed) return EmitConsent.CONSUMED
        return EmitConsent.OK
    }

    /** 过期扫描：`ttl > 0 && now - issuedAt > ttl` 的 granted 条目置为 expired，返回本次过期的条目。 */
    fun expire(now: Long = clock()): List<ConsentEntry> {
        val expired = ledger.entries.filter { it.state == ConsentState.granted && isExpired(it, now) }
        for (entry in expired) replace(entry.copy(state = ConsentState.expired))
        return expired.map { it.copy(state = ConsentState.expired) }
    }

    fun markDirty() {
        ledger = ledger.copy(dirty = true)
    }

    fun clearDirty() {
        ledger = ledger.copy(dirty = false)
    }

    fun dirty(): Boolean = ledger.dirty

    /** 本工具到目前为止弹出的新请求数（单次写操作场景下应等于 N-06 的 `consent_popup_per_write`）。 */
    fun popupsFor(toolId: String): Int = popupsByTool[toolId] ?: 0

    /** N-06 硬验收：同一写操作（同一工具）的弹窗数不得超过 [RkConstants.consentPopupPerWrite]。 */
    fun popupsWithinBudget(toolId: String): Boolean = popupsFor(toolId) <= constants.consentPopupPerWrite

    private fun issueNew(entry: ConsentEntry, now: Long): ConsentEntry {
        require(ledger.entries.none { it.consentId == entry.consentId }) { "consent_id already recorded: ${entry.consentId}" }
        issuedAtByConsentId[entry.consentId] = now
        val tool = entry.idempotencyKey.getOrNull(2).orEmpty()
        popupsByTool[tool] = (popupsByTool[tool] ?: 0) + 1
        ledger = ledger.copy(entries = ledger.entries + entry, dirty = true)
        return entry
    }

    private fun isReusable(entry: ConsentEntry, now: Long): Boolean = when (entry.state) {
        ConsentState.granted -> isUsable(entry, now)
        ConsentState.denied, ConsentState.revoked -> true
        ConsentState.expired -> false
    }

    private fun isUsable(entry: ConsentEntry, now: Long): Boolean =
        entry.state == ConsentState.granted && !isExpired(entry, now) &&
            !(entry.scope == ConsentScope.one_shot && entry.consumed)

    private fun isExpired(entry: ConsentEntry, now: Long): Boolean {
        if (entry.ttlMs <= 0) return false
        val issuedAt = issuedAtByConsentId.getOrPut(entry.consentId) { now }
        return now - issuedAt > entry.ttlMs
    }

    private fun find(consentId: String): ConsentEntry? = ledger.entries.firstOrNull { it.consentId == consentId }

    private fun replace(updated: ConsentEntry) {
        ledger = ledger.copy(
            entries = ledger.entries.map { if (it.consentId == updated.consentId) updated else it },
            dirty = true,
        )
    }

    private fun ConsentEntry.toolIdOrNull(): String? = idempotencyKey.getOrNull(2)
}
