package com.apex.agent.core.cluster.verification

import com.apex.agent.core.cluster.model.ContractBlock
import com.apex.agent.core.cluster.model.ExclusionProof
import com.apex.agent.core.cluster.model.ContextFork
import com.apex.agent.core.cluster.model.ForkedFile
import com.apex.agent.core.cluster.model.ConfirmedFact
import java.security.MessageDigest

/**
 * # 独立验证链（V3 终版 §14.3 / §4.2）
 *
 * 与 engine/cognition 物理隔离：producer 不自证。本模块只做「证据规则 + 串行合并 +
 * 排除证明校验」，不持 LlmClient，不派发任务。
 */

/** 派发前跑：fileOwnership 重叠即拒绝并行（CONTRACT 相就拦，不等合并期）。 */
interface DisjointAuditor {
    /** 返回冲突详情；空 = 可并行。 */
    fun audit(contract: ContractBlock): DisjointReport
}

data class DisjointReport(
    val conflicts: Map<String, Set<String>>,
    val parallelSafe: Boolean,
) {
    companion object {
        val SAFE = DisjointReport(emptyMap(), parallelSafe = true)
    }
}

class GlobDisjointAuditor : DisjointAuditor {
    override fun audit(contract: ContractBlock): DisjointReport {
        val exact = contract.ownershipOverlaps()
        if (exact.isNotEmpty()) return DisjointReport(exact, parallelSafe = false)
        // glob 语义交叉：slot-a 的 src/**.kt 与 slot-b 的 src/x.kt 视为重叠
        val owners = contract.fileOwnership.entries.flatMap { (slot, globs) -> globs.map { slot to it } }
        val conflicts = LinkedHashMap<String, MutableSet<String>>()
        for (i in owners.indices) {
            for (j in i + 1 until owners.size) {
                val (slotA, globA) = owners[i]
                val (slotB, globB) = owners[j]
                if (slotA == slotB) continue
                if (globIntersects(globA, globB)) {
                    val key = listOf(globA, globB).sorted().joinToString(" ∩ ")
                    conflicts.getOrPut(key) { LinkedHashSet() }.apply { add(slotA); add(slotB) }
                }
            }
        }
        return DisjointReport(conflicts, parallelSafe = conflicts.isEmpty())
    }

    private fun globIntersects(a: String, b: String): Boolean {
        if (a == b) return true
        val aDouble = a.contains("**")
        val bDouble = b.contains("**")
        return when {
            aDouble && bDouble -> commonPrefixDirs(a, b) >= 1
            aDouble -> b.startsWith(dirPrefix(a))
            bDouble -> a.startsWith(dirPrefix(b))
            else -> false
        }
    }

    private fun dirPrefix(glob: String): String = glob.substringBefore("**")

    private fun commonPrefixDirs(a: String, b: String): Int {
        val pa = dirPrefix(a).split('/').filter { it.isNotEmpty() }
        val pb = dirPrefix(b).split('/').filter { it.isNotEmpty() }
        var n = 0
        while (n < pa.size && n < pb.size && pa[n] == pb[n]) n++
        return n
    }
}

/** 排除证明校验：hashOfIncludedContext 必须与实际注入内容一致（§9.3）。 */
class ExclusionProofVerifier {

    /** 按规范顺序规范化 fork 内容再哈希。 */
    fun hashOf(fork: ContextFork): String {
        val sb = StringBuilder()
        fork.readFiles.sortedBy { it.path }.forEach {
            sb.append(it.path).append('\u0000').append(it.sha256).append('\u0001')
        }
        fork.confirmedFacts.sortedBy { it.key }.forEach {
            sb.append(it.key).append('\u0000').append(it.value).append('\u0001')
        }
        sb.append(fork.toolResultDigest ?: "").append('\u0001')
        fork.artifactRefs.sortedBy { it.v }.forEach { sb.append(it.v).append('\u0001') }
        return sha256Hex(sb.toString().toByteArray(Charsets.UTF_8))
    }

    fun verify(fork: ContextFork, proof: ExclusionProof): Boolean {
        if (proof.schemaVersion != ExclusionProof.EXCLUSION_PROOF_SCHEMA_VERSION) return false
        if (!proof.excludedFullParentHistory || !proof.excludedPeerRawThoughts ||
            !proof.excludedSecrets || !proof.excludedUngrantedMemory
        ) {
            return false
        }
        return MessageDigest.isEqual(
            proof.hashOfIncludedContext.toByteArray(Charsets.UTF_8),
            hashOf(fork).toByteArray(Charsets.UTF_8),
        )
    }

    /** 生成证明（cognition 的 ContextForkBuilder 产出后调用）。 */
    fun prove(fork: ContextFork): ExclusionProof = ExclusionProof(hashOfIncludedContext = hashOf(fork))
}

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
