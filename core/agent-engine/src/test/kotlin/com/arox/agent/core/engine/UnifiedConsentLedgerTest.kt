package com.arox.agent.core.engine

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 统一同意账本（Spec 2.2 修订 §4.4 两门合一）：两条门的用户答复落同一本账；
 * 会话放行查询按 issuer 隔离；决策序列 append-only 可审计。
 */
class UnifiedConsentLedgerTest {

    private class FakeGateway(private val optionId: String) : UserQuestionGateway {
        override suspend fun ask(question: AgentQuestion): AgentAnswer =
            AgentAnswer(questionId = question.id, selectedOptionId = optionId)
    }

    @Test
    fun `both gates write their user decisions into the same ledger`() = runTest {
        val ledger = UnifiedConsentLedger { 1_000L }
        val commandGate = CommandPermissionGate(FakeGateway("allow_session"), ledger)
        val intentGate = DeviceIntentGate(
            ask = { AgentAnswer("q", "allow_once") },
            ledger = ledger,
        )

        assertTrue(commandGate.ensureAllowed("rm -rf /data/local/tmp/x"))
        assertTrue(intentGate.decide("package.uninstall_for_user", DeviceGateRisk.CRITICAL, reversible = false, dryRun = false) is DeviceGateDecision.Allow)

        val entries = ledger.entries()
        assertEquals(2, entries.size)
        assertEquals(UnifiedConsentLedger.Issuer.COMMAND_GATE, entries[0].issuer)
        assertEquals("rm -rf /data/local/tmp/x", entries[0].subject)
        assertEquals(UnifiedConsentLedger.Decision.ALLOW_SESSION, entries[0].decision)
        assertEquals(UnifiedConsentLedger.Issuer.DCP, entries[1].issuer)
        assertEquals("package.uninstall_for_user", entries[1].subject)
        assertEquals(UnifiedConsentLedger.Decision.ALLOW_ONCE, entries[1].decision)
        assertEquals(1_000L, entries[0].at)

        // 会话放行查询：各门只见自己的记录（口径不串门）
        assertTrue(ledger.isSessionAllowed(UnifiedConsentLedger.Issuer.COMMAND_GATE, "rm -rf /data/local/tmp/x"))
        assertFalse(ledger.isSessionAllowed(UnifiedConsentLedger.Issuer.DCP, "rm -rf /data/local/tmp/x"))
        assertFalse(ledger.isSessionAllowed(UnifiedConsentLedger.Issuer.COMMAND_GATE, "package.uninstall_for_user"))
    }

    @Test
    fun `denials are decisions too and count toward the denial signal`() = runTest {
        val ledger = UnifiedConsentLedger { 0L }
        val gate = CommandPermissionGate(FakeGateway("deny"), ledger)

        assertFalse(gate.ensureAllowed("dd if=/dev/zero of=/dev/sda"))
        assertFalse(gate.ensureAllowed("dd if=/dev/zero of=/dev/sda"))
        assertEquals(2, ledger.denialsFor(UnifiedConsentLedger.Issuer.COMMAND_GATE, "dd if=/dev/zero of=/dev/sda"))
        assertEquals(listOf(UnifiedConsentLedger.Decision.DENY, UnifiedConsentLedger.Decision.DENY), ledger.entries().map { it.decision })
        // 拒绝不产生任何会话放行
        assertFalse(ledger.isSessionAllowed(UnifiedConsentLedger.Issuer.COMMAND_GATE, "dd if=/dev/zero of=/dev/sda"))
    }

    @Test
    fun `allow_once never grants a session and the late allow_session on irreversible intents is denied`() = runTest {
        val ledger = UnifiedConsentLedger { 0L }
        val commandGate = CommandPermissionGate(FakeGateway("allow_once"), ledger)
        assertTrue(commandGate.ensureAllowed("rm -rf /data/local/tmp/y"))
        assertFalse(ledger.isSessionAllowed(UnifiedConsentLedger.Issuer.COMMAND_GATE, "rm -rf /data/local/tmp/y"))

        // 不可逆意图的迟到 allow_session（防御分支）按拒绝入账，不放行
        val asked = AtomicInteger(0)
        val intentGate = DeviceIntentGate(
            ask = { asked.incrementAndGet(); AgentAnswer("q", "allow_session") },
            ledger = ledger,
        )
        assertTrue(
            intentGate.decide("file.purge", DeviceGateRisk.CRITICAL, reversible = false, dryRun = false) is DeviceGateDecision.Deny,
        )
        assertEquals(
            UnifiedConsentLedger.Decision.DENY,
            ledger.entries().last { it.issuer == UnifiedConsentLedger.Issuer.DCP && it.subject == "file.purge" }.decision,
        )
    }

    @Test
    fun `a ledger-less gate behaves exactly as before`() = runTest {
        val gate = CommandPermissionGate(FakeGateway("allow_once"))
        assertTrue(gate.ensureAllowed("rm -rf /data/local/tmp/z"))
        assertTrue(gate.ensureAllowed("reboot"))
    }

    @Test
    fun `reset clears the session state`() {
        val ledger = UnifiedConsentLedger { 0L }
        ledger.record(UnifiedConsentLedger.Issuer.COMMAND_GATE, "rm -rf x", UnifiedConsentLedger.Decision.ALLOW_SESSION)
        assertTrue(ledger.isSessionAllowed(UnifiedConsentLedger.Issuer.COMMAND_GATE, "rm -rf x"))
        ledger.reset()
        assertTrue(ledger.entries().isEmpty())
        assertFalse(ledger.isSessionAllowed(UnifiedConsentLedger.Issuer.COMMAND_GATE, "rm -rf x"))
    }
}
