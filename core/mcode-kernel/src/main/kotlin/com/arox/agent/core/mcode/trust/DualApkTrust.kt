package com.arox.agent.core.mcode.trust

import com.arox.agent.core.mcode.RkConstants
import kotlin.math.abs

/**
 * 双 APK 信任与配对（Spec 01 §7.2 双 APK 形态 + Spec 2.2 修订 A5 / B7）。
 *
 * 两 APK 独立包名、独立签名或至少独立证书指纹登记；**禁 sharedUserId**（00 F7：API 29 废弃且不支持迁移）。
 */
enum class TrustMode {
    /** 主路径：同签名 + signature 级自定义 permission。 */
    SIGNATURE_PERMISSION,

    /** enterprise 选项：执行器独立签名，必须补 Play Integrity / 硬件密钥证明。 */
    ENTERPRISE_INDEPENDENT,
}

enum class TrustVerdict(val description: String) {
    OK("signature / attestation chain accepted"),
    REJECTED_SIGNATURE_MISMATCH("executor signature does not match the main APK"),
    REJECTED_INDEPENDENT_NEEDS_INTEGRITY_AND_HW_KEY("independent executor requires Play Integrity attestation and a hardware-backed key"),
    REJECTED_SHARED_USER_ID_FORBIDDEN("sharedUserId is deprecated (API 29) and non-migratable; dual APK must stay separate UIDs"),
}

/**
 * 修订 A5：主路径 = 同签名 + signature 级自定义 permission；独立签名只作 enterprise 选项，
 * 且必须同时具备 Play Integrity 证明与硬件密钥——三者缺一即拒绝绑定，不降级放行。
 */
object DualApkTrust {

    /** 不含 manifest 约束的信任判定。 */
    fun evaluate(
        mode: TrustMode,
        sameSignature: Boolean,
        integrityAttested: Boolean?,
        hardwareBackedKey: Boolean?,
    ): TrustVerdict = when (mode) {
        TrustMode.SIGNATURE_PERMISSION -> if (sameSignature) TrustVerdict.OK else TrustVerdict.REJECTED_SIGNATURE_MISMATCH
        TrustMode.ENTERPRISE_INDEPENDENT ->
            if (integrityAttested == true && hardwareBackedKey == true) TrustVerdict.OK
            else TrustVerdict.REJECTED_INDEPENDENT_NEEDS_INTEGRITY_AND_HW_KEY
    }

    /** 绑定前的完整判定：manifest 出现 sharedUserId 一票否决，其余交给 [evaluate]。 */
    fun evaluateBinding(
        mode: TrustMode,
        sameSignature: Boolean,
        integrityAttested: Boolean?,
        hardwareBackedKey: Boolean?,
        sharedUserId: Boolean,
    ): TrustVerdict =
        if (sharedUserId) TrustVerdict.REJECTED_SHARED_USER_ID_FORBIDDEN else evaluate(mode, sameSignature, integrityAttested, hardwareBackedKey)
}

/** 握手用的版本身份：主 / 执行器 versionCode、协议版本与最低协议版本、执行器签名摘要。 */
data class ExecutorIdentity(
    val mainVersionCode: Int,
    val executorVersionCode: Int,
    val protocolVersion: Int,
    val minProtocolVersion: Int,
    val signatureSha256: String,
)

enum class HandshakeResult { OK, NEEDS_UPGRADE, REJECTED }

/**
 * N/N-1 版本矩阵：`|main - executor| <= RkConstants.PAIRING_MATRIX_WIDTH` 且 `protocolVersion >= minProtocolVersion`。
 * 协议低于最低 → REJECTED（不一致即拒绝绑定）；版本差超宽 → NEEDS_UPGRADE；两者都不满足时协议否决优先。
 */
object PairingMatrix {

    fun handshake(identity: ExecutorIdentity): HandshakeResult {
        if (identity.protocolVersion < identity.minProtocolVersion) return HandshakeResult.REJECTED
        if (abs(identity.mainVersionCode - identity.executorVersionCode) > RkConstants.PAIRING_MATRIX_WIDTH) {
            return HandshakeResult.NEEDS_UPGRADE
        }
        return HandshakeResult.OK
    }
}

enum class PairingState { IDLE, AWAITING_EXECUTOR_UPGRADE, COMMITTED, ROLLED_BACK }

/**
 * 修订 B7：主 APK 切新槽后进入「等待执行器升级」，握手成功才提交槽位；否则回滚旧槽。
 * 非法迁移返回当前状态而不抛异常（更新链路不能在切槽中途崩），返回值即结果状态。
 */
class PairingUpdate {

    var state: PairingState = PairingState.IDLE
        private set

    var stagedMainVersion: Int? = null
        private set

    /** IDLE | COMMITTED | ROLLED_BACK → AWAITING_EXECUTOR_UPGRADE；已在等待执行器时忽略重复切槽（单槽模型）。 */
    fun stage(mainNewVersion: Int): PairingState {
        require(mainNewVersion > 0) { "version code must be positive" }
        if (state == PairingState.AWAITING_EXECUTOR_UPGRADE) return state
        stagedMainVersion = mainNewVersion
        state = PairingState.AWAITING_EXECUTOR_UPGRADE
        return state
    }

    /** OK → COMMITTED；NEEDS_UPGRADE → 继续等待；REJECTED → ROLLED_BACK。未在等待执行器时为 no-op。 */
    fun onHandshake(result: HandshakeResult): PairingState {
        if (state != PairingState.AWAITING_EXECUTOR_UPGRADE) return state
        state = when (result) {
            HandshakeResult.OK -> PairingState.COMMITTED
            HandshakeResult.NEEDS_UPGRADE -> PairingState.AWAITING_EXECUTOR_UPGRADE
            HandshakeResult.REJECTED -> PairingState.ROLLED_BACK
        }
        return state
    }

    /** 只有 COMMITTED 可提交（no-op）；AWAITING_EXECUTOR_UPGRADE 直接提交即回滚——绝不提交未经握手确认的槽位。 */
    fun commit(): PairingState {
        if (state == PairingState.AWAITING_EXECUTOR_UPGRADE) {
            state = PairingState.ROLLED_BACK
        }
        return state
    }
}
