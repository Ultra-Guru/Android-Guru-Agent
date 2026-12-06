package com.arox.agent.core.mcode.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * ResumeBundle（卷04 A4-6）。续跑只认三份权威源：TaskJournal + 全量 trace + pruned_hash。
 * working memory 不是权威源，重建出来的上下文标 `reconstructed`（M-22）；重放 ≠ 重做（M-24）。
 */
@Serializable
data class AuthoritativeSources(
    @SerialName("journal_ref") val journalRef: String,
    @SerialName("full_trace_ref") val fullTraceRef: String,
    @SerialName("pruned_hash") val prunedHash: String,
)

@Serializable
data class ResumeBundle(
    @SerialName("resume_id") val resumeId: String,
    @SerialName("run_id") val runId: String,
    @SerialName("checkpoint_seq") val checkpointSeq: Long,
    @SerialName("authoritative_sources") val authoritativeSources: AuthoritativeSources,
    @SerialName("assembly_version") val assemblyVersion: String,
    @SerialName("plan_epoch") val planEpoch: Int,
    @SerialName("pending_consents") val pendingConsents: List<String> = emptyList(),
    @SerialName("verified_artifacts") val verifiedArtifacts: List<String> = emptyList(),
    /** 0 | 1：S-21 续跑不重置、重放不回退。 */
    @SerialName("reflection_used") val reflectionUsed: Int,
    @SerialName("receipt_ids_committed") val receiptIdsCommitted: List<String> = emptyList(),
) {
    init {
        require(checkpointSeq >= 0) { "checkpoint_seq must be >= 0" }
        require(reflectionUsed == 0 || reflectionUsed == 1) { "reflection_used is 0|1" }
    }
}
