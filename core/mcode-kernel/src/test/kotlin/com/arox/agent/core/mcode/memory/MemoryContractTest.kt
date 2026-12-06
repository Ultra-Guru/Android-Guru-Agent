package com.arox.agent.core.mcode.memory

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.verdict.Verdict
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MemoryContract 契约锁（卷04 §2.2 / §3 + Spec 2.2 修订 B3/P1）：七个 memory.* 描述符、recall 边界与主键规则、
 * 巩固门四条件、内存端口的 key 匹配 / 粒度 / 证据 / TTL（假钟）。
 */
class MemoryContractTest {

    private fun request(
        key: String = "settings.notification.disable",
        granularity: RecallGranularity = RecallGranularity.fact,
        maxItems: Int = 8,
        evidenceRequired: Boolean = true,
    ) = RecallRequest(
        functionalKey = key,
        intentKey = "turn_off_notifications",
        aciVersion = "2.1",
        granularity = granularity,
        maxItems = maxItems,
        evidenceRequired = evidenceRequired,
    )

    private fun item(
        key: String,
        granularity: RecallGranularity = RecallGranularity.fact,
        fetchedAt: Long = 100L,
        sha256: String? = "sha256:" + RkJson.sha256Hex(key).take(16),
        expiresAt: Long? = null,
    ) = MemoryItem(
        key = key,
        value = JsonPrimitive("v-$key"),
        source = "run-9f2c",
        fetchedAt = fetchedAt,
        sha256 = sha256,
        granularity = granularity,
        expiresAt = expiresAt,
    )

    private fun input(
        verdict: Verdict = Verdict.SUCCESS,
        validatorsPassed: Boolean = true,
        receiptsPresent: Boolean = true,
        pin: MemoryVersionPin? = MemoryVersionPin(definitionHash = "sha256:def", marketLock = "market.lock@7", slotGeneration = 42),
    ) = ConsolidationInput(
        runId = "run-9f2c",
        verdict = verdict,
        validatorsPassed = validatorsPassed,
        receiptsPresent = receiptsPresent,
        traceRef = "trace://run-9f2c",
        pin = pin,
    )

    // ── 描述符（§3.1）───────────────────────────────────────────────────────────

    @Test
    fun `描述符集合恰为七个 memory 描述符且全部以命名空间前缀开头`() {
        assertEquals(7, MemoryDescriptors.ALL.size)
        assertEquals(
            setOf("recall", "append_trace", "append_note", "invalidate", "pin_constraint", "merge_proposal", "read_carry"),
            MemoryDescriptors.ALL.map { it.removePrefix(MemoryDescriptors.NAMESPACE_PREFIX) }.toSet(),
        )
        assertTrue(MemoryDescriptors.ALL.all { it.startsWith("mcode.local.memory.") })
        assertEquals(MemoryDescriptors.RECALL, "mcode.local.memory.recall")
        assertEquals(MemoryDescriptors.READ_CARRY, "mcode.local.memory.read_carry")
        assertTrue(MemoryDescriptors.ALL.containsAll(listOf(MemoryDescriptors.RECALL, MemoryDescriptors.APPEND_TRACE, MemoryDescriptors.APPEND_NOTE, MemoryDescriptors.INVALIDATE, MemoryDescriptors.PIN_CONSTRAINT, MemoryDescriptors.MERGE_PROPOSAL, MemoryDescriptors.READ_CARRY)))
        assertTrue(MemoryDescriptors.isMemoryDescriptor(MemoryDescriptors.PIN_CONSTRAINT))
        assertFalse(MemoryDescriptors.isMemoryDescriptor("mcode.local.device.toggle"))
    }

    @Test
    fun `merge_proposal 是唯一需要能力位的描述符`() {
        for (id in MemoryDescriptors.ALL) {
            val expected = if (id == MemoryDescriptors.MERGE_PROPOSAL) listOf("user_consent") else emptyList()
            assertEquals(expected, MemoryDescriptors.requiredCapabilities(id))
        }
        assertEquals("user_or_pipeline", RkConstants.DEFAULT.mergeProposalRequires)
    }

    // ── RecallRequest / RecallKeyRules（§2.2）────────────────────────────────────

    @Test
    fun `RecallRequest max_items 边界 1 与 32 合法、0 与 33 拒绝`() {
        assertEquals(1, request(maxItems = 1).maxItems)
        assertEquals(32, request(maxItems = 32).maxItems)
        assertThrows(IllegalArgumentException::class.java) { request(maxItems = 0) }
        assertThrows(IllegalArgumentException::class.java) { request(maxItems = 33) }
        assertEquals(8, RecallRequest(functionalKey = "k", intentKey = "i", aciVersion = "1", granularity = RecallGranularity.episode).maxItems)
    }

    @Test
    fun `RecallRequest 拒绝禁止主键与空 intent_key 或 aci_version`() {
        assertThrows(IllegalArgumentException::class.java) { request(key = "screenshot:sha256:abc") }
        assertThrows(IllegalArgumentException::class.java) { request(key = " ") }
        assertThrows(IllegalArgumentException::class.java) { request(key = "k").copy(intentKey = "") }
        assertThrows(IllegalArgumentException::class.java) { request(key = "k").copy(aciVersion = "") }
    }

    @Test
    fun `RecallKeyRules 禁止前缀大小写不敏感且空白键非法`() {
        assertEquals(setOf("screenshot:", "ui:", "coord:", "vt100:", "dom:"), RecallKeyRules.FORBIDDEN_KEY_PREFIXES)
        for (prefix in RecallKeyRules.FORBIDDEN_KEY_PREFIXES) {
            assertFalse(prefix, RecallKeyRules.isLegalKey("${prefix}abc"))
            assertEquals(prefix, RecallKeyRules.forbiddenPrefix("${prefix}abc"))
        }
        assertFalse(RecallKeyRules.isLegalKey("Screenshot:9f2c"))
        assertEquals("screenshot:", RecallKeyRules.forbiddenPrefix(" Screenshot:9f2c"))
        assertFalse(RecallKeyRules.isLegalKey(""))
        assertFalse(RecallKeyRules.isLegalKey("   "))
        assertTrue(RecallKeyRules.isLegalKey("settings.notification.disable"))
        assertTrue(RecallKeyRules.isLegalKey("ui.settings.notifications"))
        assertNull(RecallKeyRules.forbiddenPrefix("ui.settings.notifications"))
    }

    // ── ConsolidationGate（§7.4 / M-11）────────────────────────────────────────

    @Test
    fun `ConsolidationGate 仅在 SUCCESS 加验证器加回执加 pin 齐备时接受`() {
        val ok = ConsolidationGate.eligible(input())
        assertTrue(ok.accepted)
        assertNull(ok.reason)
        for (v in Verdict.entries.filter { it != Verdict.SUCCESS }) {
            val r = ConsolidationGate.eligible(input(verdict = v))
            assertFalse(r.accepted)
            assertEquals("${ConsolidationGate.REASON_VERDICT_NOT_SUCCESS}:$v", r.reason)
        }
        assertFalse(ConsolidationGate.eligible(input(validatorsPassed = false)).accepted)
        assertFalse(ConsolidationGate.eligible(input(receiptsPresent = false)).accepted)
        assertFalse(ConsolidationGate.eligible(input(pin = null)).accepted)
    }

    @Test
    fun `ConsolidationGate 按固定顺序给出首个拒绝原因且 SUCCESS 自评本身不够`() {
        val allMissing = input(verdict = Verdict.FAILED, validatorsPassed = false, receiptsPresent = false, pin = null)
        assertEquals("${ConsolidationGate.REASON_VERDICT_NOT_SUCCESS}:FAILED", ConsolidationGate.eligible(allMissing).reason)
        assertEquals(ConsolidationGate.REASON_VALIDATORS_NOT_PASSED, ConsolidationGate.eligible(input(validatorsPassed = false, receiptsPresent = false, pin = null)).reason)
        assertEquals(ConsolidationGate.REASON_RECEIPTS_MISSING, ConsolidationGate.eligible(input(receiptsPresent = false, pin = null)).reason)
        assertEquals(ConsolidationGate.REASON_PIN_MISSING, ConsolidationGate.eligible(input(pin = null)).reason)
        val selfOnly = input(validatorsPassed = false, receiptsPresent = false, pin = null)
        assertFalse(ConsolidationGate.eligible(selfOnly).accepted)
    }

    // ── InMemoryMemoryPort ─────────────────────────────────────────────────────

    @Test
    fun `InMemoryMemoryPort recall 按 key 前缀、粒度、证据与 max_items 过滤`() = runTest {
        val port = InMemoryMemoryPort { 1_000L }
        port.putAll(
            listOf(
                item("settings.notification.disable", fetchedAt = 10),
                item("settings.notification.disable/alias", fetchedAt = 30, granularity = RecallGranularity.episode),
                item("settings.notifications.other", fetchedAt = 20),
                item("unrelated.key", fetchedAt = 40),
                item("settings.notification.disable/legacy", fetchedAt = 50, sha256 = null),
            ),
        )
        assertEquals(5, port.size())
        assertEquals(listOf("settings.notification.disable", "settings.notification.disable/alias", "settings.notification.disable/legacy", "settings.notifications.other", "unrelated.key"), port.keys().sorted())

        val facts = port.recall(request())
        assertEquals(listOf("settings.notification.disable"), facts.map { it.key })
        assertTrue(facts.all { it.granularity == RecallGranularity.fact && it.sha256 != null })

        val episodes = port.recall(request(granularity = RecallGranularity.episode))
        assertEquals(listOf("settings.notification.disable/alias"), episodes.map { it.key })
        assertTrue(port.recall(request(granularity = RecallGranularity.procedure)).isEmpty())

        val withoutEvidence = port.recall(request(evidenceRequired = false))
        assertEquals(listOf("settings.notification.disable/legacy", "settings.notification.disable"), withoutEvidence.map { it.key })
        val limited = port.recall(request(evidenceRequired = false, maxItems = 1))
        assertEquals(listOf("settings.notification.disable/legacy"), limited.map { it.key })
        assertEquals("v-settings.notification.disable", port.get("settings.notification.disable")!!.value.jsonPrimitive.content)
        assertNull(port.get("missing"))
    }

    @Test
    fun `InMemoryMemoryPort TTL 到期条目不再返回并被清理`() = runTest {
        var now = 1_000L
        val port = InMemoryMemoryPort { now }
        port.put(item("alias.settings", expiresAt = 2_000L))
        port.put(item("fact.persistent"))
        assertEquals(2, port.size())
        assertEquals(listOf("alias.settings"), port.recall(request(key = "alias.settings")).map { it.key })

        now = 1_999L
        assertEquals(1, port.recall(request(key = "alias.settings")).size)

        now = 2_000L
        assertTrue(port.recall(request(key = "alias.settings")).isEmpty())
        assertEquals(1, port.size())
        assertEquals(listOf("fact.persistent"), port.keys())
        assertEquals(0, port.purgeExpired())

        port.put(item("alias.expired", expiresAt = 1_500L))
        assertNull(port.get("alias.expired"))
        assertEquals(1, port.size())
    }

    @Test
    fun `InMemoryMemoryPort consolidate 只记录被门接受的输入`() = runTest {
        val port = InMemoryMemoryPort { 1_000L }
        val accepted = port.consolidate(input())
        assertTrue(accepted.accepted)
        assertNull(accepted.reason)
        val rejected = port.consolidate(input(validatorsPassed = false))
        assertFalse(rejected.accepted)
        assertEquals(ConsolidationGate.REASON_VALIDATORS_NOT_PASSED, rejected.reason)
        assertEquals(listOf("run-9f2c"), port.acceptedConsolidations().map { it.runId })
        assertEquals(1, port.rejectedConsolidationCount())
        assertEquals("trace://run-9f2c", port.acceptedConsolidations().single().traceRef)
        port.clear()
        assertEquals(0, port.size())
        assertTrue(port.acceptedConsolidations().isEmpty())
        assertEquals(0, port.rejectedConsolidationCount())
    }

    @Test
    fun `InMemoryMemoryPort put 拒绝非法主键且同 key 覆盖`() {
        val port = InMemoryMemoryPort { 1_000L }
        assertThrows(IllegalArgumentException::class.java) { port.put(item("ui:fingerprint-9f2c")) }
        assertThrows(IllegalArgumentException::class.java) { port.put(item("dom:7")) }
        port.put(item("k", fetchedAt = 1))
        port.put(item("k", fetchedAt = 2))
        assertEquals(1, port.size())
        assertEquals(2L, port.get("k")!!.fetchedAt)
    }

    // ── 序列化纪律 ──────────────────────────────────────────────────────────────

    @Test
    fun `RecallRequest 与 MemoryItem 与 ConsolidationInput 序列化使用 snake_case 且可 strict 回读`() {
        val req = request()
        val reqJson = RkJson.strict.encodeToString(RecallRequest.serializer(), req)
        for (key in listOf("\"functional_key\"", "\"intent_key\"", "\"aci_version\"", "\"variant\":\"modern-exec\"", "\"device_tier\":\"default\"", "\"granularity\":\"fact\"", "\"max_items\":8", "\"evidence_required\":true", "\"requested_by\":null")) {
            assertTrue("missing $key in $reqJson", reqJson.contains(key))
        }
        assertEquals(req, RkJson.strict.decodeFromString(RecallRequest.serializer(), reqJson))

        val it = item("settings.notification.disable", expiresAt = 5L)
        val itemJson = RkJson.strict.encodeToString(MemoryItem.serializer(), it)
        assertTrue(itemJson.contains("\"fetched_at\":100"))
        assertTrue(itemJson.contains("\"expires_at\":5"))
        assertEquals(it, RkJson.strict.decodeFromString(MemoryItem.serializer(), itemJson))

        val ci = input()
        val ciJson = RkJson.strict.encodeToString(ConsolidationInput.serializer(), ci)
        assertTrue(ciJson.contains("\"validators_passed\":true"))
        assertTrue(ciJson.contains("\"receipts_present\":true"))
        assertTrue(ciJson.contains("\"trace_ref\":\"trace://run-9f2c\""))
        assertTrue(ciJson.contains("\"definition_hash\":\"sha256:def\""))
        assertTrue(ciJson.contains("\"market_lock\":\"market.lock@7\""))
        assertEquals(ci, RkJson.strict.decodeFromString(ConsolidationInput.serializer(), ciJson))
        assertNotNull(RkJson.strict.encodeToString(ConsolidationResult.serializer(), ConsolidationResult(true, null)))
    }
}
