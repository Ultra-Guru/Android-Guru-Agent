package com.arox.agent.core.mcode.trust

import com.arox.agent.core.mcode.RkConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 双 APK 信任（Spec 2.2 修订 A5）、N/N-1 配对矩阵与切槽状态机（修订 B7）。
 */
class DualApkTrustTest {

    private fun identity(main: Int, executor: Int, protocol: Int = 3, min: Int = 2) =
        ExecutorIdentity(main, executor, protocol, min, "sha256:sig")

    // ── DualApkTrust ──────────────────────────────────────────────────────────

    @Test
    fun `signature mode passes only with the same signature`() {
        assertEquals(TrustVerdict.OK, DualApkTrust.evaluate(TrustMode.SIGNATURE_PERMISSION, true, null, null))
        assertEquals(TrustVerdict.OK, DualApkTrust.evaluate(TrustMode.SIGNATURE_PERMISSION, true, false, false))
        assertEquals(TrustVerdict.REJECTED_SIGNATURE_MISMATCH, DualApkTrust.evaluate(TrustMode.SIGNATURE_PERMISSION, false, true, true))
    }

    @Test
    fun `enterprise independent mode requires both integrity attestation and a hardware backed key`() {
        val rejected = TrustVerdict.REJECTED_INDEPENDENT_NEEDS_INTEGRITY_AND_HW_KEY
        assertEquals(TrustVerdict.OK, DualApkTrust.evaluate(TrustMode.ENTERPRISE_INDEPENDENT, false, true, true))
        assertEquals(rejected, DualApkTrust.evaluate(TrustMode.ENTERPRISE_INDEPENDENT, true, null, true))
        assertEquals(rejected, DualApkTrust.evaluate(TrustMode.ENTERPRISE_INDEPENDENT, true, true, false))
        assertEquals(rejected, DualApkTrust.evaluate(TrustMode.ENTERPRISE_INDEPENDENT, true, true, null))
        assertEquals(rejected, DualApkTrust.evaluate(TrustMode.ENTERPRISE_INDEPENDENT, true, false, true))
    }

    @Test
    fun `sharedUserId is forbidden in every mode even when everything else passes`() {
        for (mode in TrustMode.entries) {
            assertEquals(TrustVerdict.REJECTED_SHARED_USER_ID_FORBIDDEN, DualApkTrust.evaluateBinding(mode, true, true, true, sharedUserId = true))
        }
        assertEquals(TrustVerdict.OK, DualApkTrust.evaluateBinding(TrustMode.SIGNATURE_PERMISSION, true, null, null, sharedUserId = false))
        assertEquals(TrustVerdict.OK, DualApkTrust.evaluateBinding(TrustMode.ENTERPRISE_INDEPENDENT, false, true, true, sharedUserId = false))
        assertEquals(TrustVerdict.REJECTED_SIGNATURE_MISMATCH, DualApkTrust.evaluateBinding(TrustMode.SIGNATURE_PERMISSION, false, true, true, sharedUserId = false))
        assertEquals(
            TrustVerdict.REJECTED_INDEPENDENT_NEEDS_INTEGRITY_AND_HW_KEY,
            DualApkTrust.evaluateBinding(TrustMode.ENTERPRISE_INDEPENDENT, true, null, null, sharedUserId = false),
        )
    }

    @Test
    fun `every verdict carries a human readable description`() {
        for (verdict in TrustVerdict.entries) assertTrue(verdict.name, verdict.description.isNotBlank())
    }

    // ── PairingMatrix ─────────────────────────────────────────────────────────

    @Test
    fun `pairing matrix accepts N and N-1 within the protocol floor`() {
        assertEquals(HandshakeResult.OK, PairingMatrix.handshake(identity(10, 10)))
        assertEquals(HandshakeResult.OK, PairingMatrix.handshake(identity(10, 9)))
        assertEquals(HandshakeResult.OK, PairingMatrix.handshake(identity(9, 10)))
        assertEquals(HandshakeResult.OK, PairingMatrix.handshake(identity(10, 10, protocol = 2, min = 2)))
        assertEquals(HandshakeResult.OK, PairingMatrix.handshake(identity(10, 9, protocol = 5, min = 2)))
    }

    @Test
    fun `pairing matrix asks for upgrade beyond the width and rejects below the protocol floor`() {
        assertEquals(HandshakeResult.NEEDS_UPGRADE, PairingMatrix.handshake(identity(10, 8)))
        assertEquals(HandshakeResult.NEEDS_UPGRADE, PairingMatrix.handshake(identity(8, 10)))
        assertEquals(HandshakeResult.REJECTED, PairingMatrix.handshake(identity(10, 10, protocol = 1, min = 2)))
        assertEquals(HandshakeResult.REJECTED, PairingMatrix.handshake(identity(10, 8, protocol = 1, min = 2)))
    }

    @Test
    fun `pairing matrix width is the kernel constant`() {
        assertEquals(1, RkConstants.PAIRING_MATRIX_WIDTH)
        assertEquals(HandshakeResult.OK, PairingMatrix.handshake(identity(10, 10 - RkConstants.PAIRING_MATRIX_WIDTH)))
        assertEquals(HandshakeResult.NEEDS_UPGRADE, PairingMatrix.handshake(identity(10, 10 - RkConstants.PAIRING_MATRIX_WIDTH - 1)))
    }

    // ── PairingUpdate ─────────────────────────────────────────────────────────

    @Test
    fun `pairing update commits only after a successful handshake`() {
        val update = PairingUpdate()
        assertEquals(PairingState.IDLE, update.state)
        assertNull(update.stagedMainVersion)

        assertEquals(PairingState.AWAITING_EXECUTOR_UPGRADE, update.stage(11))
        assertEquals(11, update.stagedMainVersion)
        assertEquals(PairingState.AWAITING_EXECUTOR_UPGRADE, update.onHandshake(HandshakeResult.NEEDS_UPGRADE))
        assertEquals(PairingState.COMMITTED, update.onHandshake(HandshakeResult.OK))
        assertEquals(PairingState.COMMITTED, update.commit())
        assertEquals(PairingState.COMMITTED, update.commit())

        assertEquals(PairingState.AWAITING_EXECUTOR_UPGRADE, update.stage(12))
        assertEquals(12, update.stagedMainVersion)
    }

    @Test
    fun `pairing update rolls back on a rejected handshake and can stage again`() {
        val update = PairingUpdate().apply { stage(11) }
        assertEquals(PairingState.ROLLED_BACK, update.onHandshake(HandshakeResult.REJECTED))
        assertEquals(PairingState.ROLLED_BACK, update.commit())
        assertEquals(11, update.stagedMainVersion)
        assertEquals(PairingState.AWAITING_EXECUTOR_UPGRADE, update.stage(11))
        assertEquals(PairingState.COMMITTED, update.onHandshake(HandshakeResult.OK))
    }

    @Test
    fun `commit from awaiting rolls the slot back`() {
        val update = PairingUpdate().apply { stage(11) }
        assertEquals(PairingState.ROLLED_BACK, update.commit())
        assertEquals(PairingState.ROLLED_BACK, update.commit())
        assertEquals(PairingState.ROLLED_BACK, update.onHandshake(HandshakeResult.OK))
    }

    @Test
    fun `stage is ignored while awaiting and handshake or commit outside awaiting is a no-op`() {
        val update = PairingUpdate()
        assertEquals(PairingState.IDLE, update.onHandshake(HandshakeResult.OK))
        assertEquals(PairingState.IDLE, update.commit())
        assertNull(update.stagedMainVersion)

        update.stage(11)
        assertEquals(PairingState.AWAITING_EXECUTOR_UPGRADE, update.stage(12))
        assertEquals(11, update.stagedMainVersion)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `stage refuses a non-positive version code`() {
        PairingUpdate().stage(0)
    }
}
