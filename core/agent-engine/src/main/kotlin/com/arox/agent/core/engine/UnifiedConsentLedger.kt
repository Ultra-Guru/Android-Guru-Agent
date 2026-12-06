package com.arox.agent.core.engine

import java.util.concurrent.CopyOnWriteArrayList

/**
 * ═══ 统一同意账本（Spec 2.2 修订 §4.4 两门合一，R4）═══
 *
 * 现状是两条门各自记各自的账：DCP 的 `confirm_token`（HMAC、绑定 diff 指纹、5 分钟窗，app 层
 * `DeviceTokenSigner` / `DevicePreflight`）与 [CommandPermissionGate]（自由文本命令）的会话放行集
 * 互不可见 —— 审计要拼两处，内核的 `ConsentBook`（每 run 唯一账本）也接不上会话级事实。
 *
 * 裁决（docs §4.4）：
 * 1. 结构化意图（DCP intents）走 DCP `confirm_token`，本账本只登记 `consent_id`，不另起弹窗；
 * 2. 自由文本命令必须 `ArgvRenderer` 化成结构化意图后再走第 1 条；不能结构化的（管道 / 元字符）走
 *    [CommandPermissionGate]，**且同样把结果写进同一本账**（本类的存在意义）；
 * 3. 两条门都不得绕过聚合层：内核只发 `Action`，执行端在 PRE_DISPATCH 校验装配 + receipt + 账本。
 *
 * 本类是**会话级、append-only** 的账：每次用户同意决策（弹窗答复）落一条 [Entry]；
 * `allow_once` 不进任何放行集（下次同类写操作必须重新取得同意，A2-16 one_shot 语义由
 * token / 弹窗本身保证），`allow_session` 进入 [isSessionAllowed] 的查询面。纯 JVM、线程安全、
 * 零 IO —— 持久化由宿主（app 层审计 / 设置页）按需消费 [entries]。
 */
class UnifiedConsentLedger(private val now: () -> Long = System::currentTimeMillis) {

    /** 决策来源门（两门合一的「两」；新增门必须显式登记自己的 issuer，不得冒用）。 */
    enum class Issuer { DCP, COMMAND_GATE }

    /** 用户决策（与两门现有弹窗选项一一对应；不发明新语义）。 */
    enum class Decision { ALLOW_ONCE, ALLOW_SESSION, DENY }

    /** 一条同意记录：谁（issuer）对什么（subject）做了什么决策、何时。 */
    data class Entry(
        val consentId: String,
        val issuer: Issuer,
        /** DCP = intentId；COMMAND_GATE = 归一化后的命令文本。 */
        val subject: String,
        val decision: Decision,
        val at: Long,
        /** 关联的 DCP auditId / confirm_token 指纹（有则记，无则 null —— 不编造）。 */
        val ref: String? = null,
    )

    private val entriesList = CopyOnWriteArrayList<Entry>()
    private var seq = 0L

    /** 落一条决策（两门在用户答复后调用；deny 也是决策，同样入账）。 */
    @Synchronized
    fun record(issuer: Issuer, subject: String, decision: Decision, ref: String? = null): Entry {
        val entry = Entry(
            consentId = "consent-${entriesList.size + 1}-${seq++}",
            issuer = issuer,
            subject = subject,
            decision = decision,
            at = now(),
            ref = ref,
        )
        entriesList.add(entry)
        return entry
    }

    /** 只读快照（审计 / 设置页消费）。 */
    fun entries(): List<Entry> = entriesList.toList()

    /**
     * 会话级放行查询：该 subject 在本会话被 [Decision.ALLOW_SESSION] 放行过。
     * 只看**该 issuer 自己**的记录 —— 两门的风险口径不同（DCP 语义分级 vs 命令文本），
     * 不允许一条命令的会话放行连带放行同名意图（或反之）。
     */
    fun isSessionAllowed(issuer: Issuer, subject: String): Boolean =
        entriesList.any { it.issuer == issuer && it.subject == subject && it.decision == Decision.ALLOW_SESSION }

    /** 被拒计数（风险面板 / 恢复提示消费：反复拒绝同一 subject 是换路信号）。 */
    fun denialsFor(issuer: Issuer, subject: String): Int =
        entriesList.count { it.issuer == issuer && it.subject == subject && it.decision == Decision.DENY }

    /** 会话边界（新会话 / clearHistory 语义由宿主决定何时调用）。 */
    fun reset() {
        entriesList.clear()
    }
}
