package com.arox.agent.core.mcode.align

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.contract.ConsentEntry
import com.arox.agent.core.mcode.contract.ConsentIssuer
import com.arox.agent.core.mcode.contract.ConsentLedger
import com.arox.agent.core.mcode.contract.ConsentRisk
import com.arox.agent.core.mcode.contract.ConsentScope
import com.arox.agent.core.mcode.contract.ConsentState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ConsentBook（卷02 A2-16）：同一写操作只弹一次（N-06）、one_shot 只消费一次、TTL 过期、
 * Emit 前校验四态、撤销、dirty 标记与旧账本恢复的签发时刻。
 */
class ConsentBookTest {

    private var now = 0L
    private val tool = "mcode.local.device.toggle"

    private fun book(entries: List<ConsentEntry> = emptyList()) =
        ConsentBook(ConsentLedger(ledgerId = "cl-1", runId = "run-1", entries = entries), clock = { now })

    private fun entry(
        consentId: String,
        args: String = "{}",
        scope: ConsentScope = ConsentScope.one_shot,
        ttl: Long = 60_000,
        state: ConsentState = ConsentState.granted,
        requestId: String = "cr-$consentId",
        toolId: String = tool,
        consumed: Boolean = false,
    ) = ConsentEntry(
        requestId = requestId,
        idempotencyKey = ConsentEntry.idempotencyKey("run-1", "pn-1", toolId, args),
        scope = scope,
        risk = ConsentRisk.write,
        ttlMs = ttl,
        issuer = ConsentIssuer.PlanGraph_user_confirm,
        state = state,
        consumed = consumed,
        consentId = consentId,
    )

    // ── 签发 / 复用 / 弹窗计数 ────────────────────────────────────────────────

    @Test
    fun `same idempotency key reuses the consent without a second popup`() {
        val book = book()
        val (first, isNewFirst) = book.request(entry("cs-1"))
        assertTrue(isNewFirst)
        assertEquals(ConsentState.granted, first.state)
        assertTrue(book.dirty())

        now += 1_000
        val (second, isNewSecond) = book.request(entry("cs-1"))
        assertFalse(isNewSecond)
        assertEquals("cs-1", second.consentId)
        assertEquals(first, second)
        assertEquals(1, book.popupsFor(tool))
        assertTrue(book.popupsWithinBudget(tool))
        assertEquals(1, book.state.entries.size)
    }

    @Test
    fun `a different write on the same tool is a new request and a new popup`() {
        val book = book()
        book.request(entry("cs-1", args = "{\"a\":1}"))
        book.request(entry("cs-2", args = "{\"a\":2}"))
        assertEquals(2, book.popupsFor(tool))
        assertFalse(book.popupsWithinBudget(tool))
        assertEquals(0, book.popupsFor("other.tool"))
        assertEquals(2, book.state.entries.size)
    }

    @Test
    fun `request uses the injected clock by default`() {
        val book = book()
        now = 5_000
        val (_, isNew) = book.request(entry("cs-1"))
        assertTrue(isNew)
        now = 65_000
        assertEquals(EmitConsent.OK, book.assertValidBeforeEmit(tool, "cs-1"))
        now = 65_001
        assertEquals(EmitConsent.EXPIRED, book.assertValidBeforeEmit(tool, "cs-1"))
    }

    @Test
    fun `denied consent is returned as is without a new popup`() {
        val book = book()
        val (issued, _) = book.request(entry("cs-1"))
        book.deny(issued.consentId)
        val (again, isNew) = book.request(entry("cs-1"))
        assertFalse(isNew)
        assertEquals(ConsentState.denied, again.state)
        assertEquals(1, book.popupsFor(tool))
    }

    @Test
    fun `expired or consumed one_shot grants are not reused on request`() {
        val book = book()
        val (first, _) = book.request(entry("cs-1"))
        assertTrue(book.consume(first.consentId))
        val (second, isNewSecond) = book.request(entry("cs-2"))
        assertTrue(isNewSecond)
        assertEquals("cs-2", second.consentId)

        now = 120_000
        val (third, isNewThird) = book.request(entry("cs-3"))
        assertTrue(isNewThird)
        assertEquals("cs-3", third.consentId)
        assertEquals(3, book.popupsFor(tool))
        assertEquals(3, book.state.entries.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `request refuses to overwrite an existing consent_id`() {
        val book = book()
        book.request(entry("cs-1"))
        book.request(entry("cs-1", args = "{\"a\":2}"))
    }

    // ── grant / deny / revoke ─────────────────────────────────────────────────

    @Test
    fun `grant deny and revoke mutate the entry and mark the ledger dirty`() {
        val book = book()
        book.request(entry("cs-1"))
        book.clearDirty()
        assertFalse(book.dirty())

        assertEquals(ConsentState.denied, book.deny("cs-1")!!.state)
        assertTrue(book.dirty())
        assertEquals(ConsentState.denied, book.state.entries.single().state)
        assertFalse(book.isGranted(tool))

        book.clearDirty()
        assertEquals(ConsentState.granted, book.grant("cs-1")!!.state)
        assertTrue(book.dirty())
        assertTrue(book.isGranted(tool))

        book.clearDirty()
        assertEquals(ConsentState.revoked, book.revoke("cs-1")!!.state)
        assertFalse(book.isGranted(tool))

        assertNull(book.grant("missing"))
        assertNull(book.deny("missing"))
        assertNull(book.revoke("missing"))
    }

    @Test
    fun `revokeAll revokes granted entries of the given requests only`() {
        val book = book()
        book.request(entry("cs-1", requestId = "cr-1"))
        book.request(entry("cs-2", requestId = "cr-2", args = "{\"a\":2}"))
        book.request(entry("cs-3", requestId = "cr-3", args = "{\"a\":3}"))
        book.deny("cs-3")
        book.clearDirty()

        assertEquals(1, book.revokeAll(setOf("cr-1", "cr-3")))
        assertTrue(book.dirty())
        assertEquals(ConsentState.revoked, book.state.entries.first { it.consentId == "cs-1" }.state)
        assertEquals(ConsentState.denied, book.state.entries.first { it.consentId == "cs-3" }.state)
        assertEquals(ConsentState.granted, book.state.entries.first { it.consentId == "cs-2" }.state)
        assertEquals(0, book.revokeAll(setOf("cr-1", "cr-9")))
    }

    // ── consume ───────────────────────────────────────────────────────────────

    @Test
    fun `consume once for one_shot and never twice`() {
        val book = book()
        val (issued, _) = book.request(entry("cs-1"))
        assertTrue(book.consume(issued.consentId))
        assertTrue(book.state.entries.single().consumed)
        assertFalse(book.consume(issued.consentId))
        assertEquals(EmitConsent.CONSUMED, book.assertValidBeforeEmit(tool, issued.consentId))
        assertFalse(book.isGranted(tool))
        assertFalse(book.consume("missing"))
    }

    @Test
    fun `session scope consent survives consume`() {
        val book = book()
        val (issued, _) = book.request(entry("cs-1", scope = ConsentScope.session))
        assertTrue(book.consume(issued.consentId))
        assertTrue(book.consume(issued.consentId))
        assertFalse(book.state.entries.single().consumed)
        assertEquals(EmitConsent.OK, book.assertValidBeforeEmit(tool, issued.consentId))
        assertTrue(book.isGranted(tool))
    }

    @Test
    fun `consume refuses entries that are not granted`() {
        val book = book()
        val (issued, _) = book.request(entry("cs-1"))
        book.revoke(issued.consentId)
        assertFalse(book.consume(issued.consentId))
    }

    // ── TTL / Emit 前校验 ─────────────────────────────────────────────────────

    @Test
    fun `ttl expiry marks granted entries expired and blocks emit`() {
        val book = book()
        val (issued, _) = book.request(entry("cs-1"))
        now = 60_000
        assertEquals(EmitConsent.OK, book.assertValidBeforeEmit(tool, issued.consentId))
        assertTrue(book.expire().isEmpty())

        now = 60_001
        assertEquals(EmitConsent.EXPIRED, book.assertValidBeforeEmit(tool, issued.consentId))
        assertEquals(ConsentState.granted, book.state.entries.single().state)
        assertFalse(book.isGranted(tool))

        val expired = book.expire()
        assertEquals(listOf("cs-1"), expired.map { it.consentId })
        assertEquals(ConsentState.expired, book.state.entries.single().state)
        assertTrue(book.dirty())
        assertTrue(book.expire().isEmpty())
        assertFalse(book.consume(issued.consentId))
        assertEquals(EmitConsent.MISSING, book.assertValidBeforeEmit(tool, issued.consentId))
    }

    @Test
    fun `ttl zero never expires`() {
        val book = book()
        val (issued, _) = book.request(entry("cs-1", ttl = 0))
        now = 10_000_000
        assertEquals(EmitConsent.OK, book.assertValidBeforeEmit(tool, issued.consentId))
        assertTrue(book.expire().isEmpty())
    }

    @Test
    fun `assertValidBeforeEmit reports MISSING for absent mismatched or denied consents`() {
        val book = book()
        assertEquals(EmitConsent.MISSING, book.assertValidBeforeEmit(tool, null))
        assertEquals(EmitConsent.MISSING, book.assertValidBeforeEmit(tool, "nope"))

        val (issued, _) = book.request(entry("cs-1"))
        assertEquals(EmitConsent.MISSING, book.assertValidBeforeEmit("other.tool", issued.consentId))
        assertEquals(EmitConsent.OK, book.assertValidBeforeEmit(tool, issued.consentId))
        assertEquals(EmitConsent.OK, book.assertValidBeforeEmit(tool, null))

        book.deny(issued.consentId)
        assertEquals(EmitConsent.MISSING, book.assertValidBeforeEmit(tool, issued.consentId))
        assertEquals(EmitConsent.MISSING, book.assertValidBeforeEmit(tool, null))
    }

    @Test
    fun `isGranted matches the tool id slot of the idempotency key`() {
        val book = book()
        book.request(entry("cs-1", toolId = "mcode.local.shell"))
        assertTrue(book.isGranted("mcode.local.shell"))
        assertFalse(book.isGranted(tool))
        assertEquals(EmitConsent.OK, book.assertValidBeforeEmit("mcode.local.shell", "cs-1"))
        assertEquals(EmitConsent.MISSING, book.assertValidBeforeEmit(tool, "cs-1"))
    }

    // ── dirty / 恢复 / schema 纯净 ─────────────────────────────────────────────

    @Test
    fun `dirty flag follows mutations and can be set manually`() {
        val book = book()
        assertFalse(book.dirty())
        book.request(entry("cs-1"))
        assertTrue(book.dirty())
        book.clearDirty()
        assertFalse(book.dirty())
        book.markDirty()
        assertTrue(book.dirty())
        book.clearDirty()
        book.consume("cs-1")
        assertTrue(book.dirty())
        assertEquals("cl-1", book.state.ledgerId)
    }

    @Test
    fun `entries restored without issuance time are issued at the first request`() {
        val book = book(listOf(entry("cs-old")))
        now = 100_000
        book.request(entry("cs-new", args = "{\"a\":2}"))
        now = 160_000
        assertEquals(EmitConsent.OK, book.assertValidBeforeEmit(tool, "cs-old"))
        now = 160_001
        assertEquals(EmitConsent.EXPIRED, book.assertValidBeforeEmit(tool, "cs-old"))
        assertEquals(1, book.popupsFor(tool))
    }

    @Test
    fun `restored entries are not expired before their issuance time is known`() {
        val book = book(listOf(entry("cs-old")))
        now = 500_000
        assertEquals(EmitConsent.OK, book.assertValidBeforeEmit(tool, "cs-old"))
        assertTrue(book.expire().isEmpty())
    }

    @Test
    fun `ledger schema stays pure and side maps are never serialized`() {
        val book = book()
        book.request(entry("cs-1"))
        val json = RkJson.strict.encodeToString(ConsentLedger.serializer(), book.state)
        assertFalse(json.contains("issuedAt"))
        assertFalse(json.contains("popups"))
        assertTrue(json.contains("\"dirty\":true"))
        assertTrue(json.contains("\"consent_id\":\"cs-1\""))
    }
}
