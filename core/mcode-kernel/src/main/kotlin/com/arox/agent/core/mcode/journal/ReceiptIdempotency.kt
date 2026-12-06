package com.arox.agent.core.mcode.journal

/**
 * ReceiptLedger —— `receipt_id` 幂等表（公理 G12；N-12 作用域 `run_id + node + attempt`）。
 *
 * 任何带副作用的工具调用派发前先查 [isCommitted]：已提交即注入缓存结果，绝不重发；
 * 执行成功后以 [commit] 登记，重复登记返回 false 并保持首次登记（重复副作用被拦截）。
 * 续跑时先用 [restore] 灌入 TaskJournal 的 `receipt_ids_committed` 并集，再开始重放。
 * 线程安全：内存实现，所有操作在同一把监视锁下完成。
 */
class ReceiptLedger {
    private val lock = Any()
    private val committedIds = LinkedHashSet<String>()

    val size: Int
        get() = synchronized(lock) { committedIds.size }

    fun isCommitted(receiptId: String): Boolean = synchronized(lock) { receiptId in committedIds }

    /**
     * 登记 receipt；已登记返回 false（调用方据此判定重复副作用并拒绝再执行）。
     */
    fun commit(receiptId: String): Boolean = synchronized(lock) {
        require(receiptId.isNotBlank()) { "receipt_id must not be blank" }
        committedIds.add(receiptId)
    }

    /** 当前已提交集合的快照（保持登记顺序）。 */
    fun committed(): Set<String> = synchronized(lock) { LinkedHashSet(committedIds) }

    /** 从 TaskJournal 恢复（续跑）；重复项静默合并。 */
    fun restore(ids: Collection<String>) = synchronized(lock) {
        for (id in ids) {
            require(id.isNotBlank()) { "receipt_id must not be blank" }
            committedIds.add(id)
        }
    }
}
