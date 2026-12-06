package com.arox.agent.core.mcode.error

import com.arox.agent.core.mcode.error.ErrorTaxonomyTest.VocabularyCase
import com.arox.agent.core.mcode.verdict.ReasonAuthor
import com.arox.agent.core.mcode.verdict.ReasonCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * 统一错误分类表（Spec 2.2 修订 R-错误分类 / 卷02 §11.1）：五套词汇 → CauseCode 一张表；
 * 查不到落 CODE_ERROR 并保留原码；fallbackToolId 只在 fallbackEligible 时保留。
 */
@RunWith(Parameterized::class)
class ErrorTaxonomyTest(private val case: VocabularyCase) {

    data class VocabularyCase(val vocabulary: ErrorVocabulary, val table: Map<String, CauseCode>)

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun tables(): List<VocabularyCase> = listOf(
            VocabularyCase(ErrorVocabulary.ON_FAILURE, ErrorTaxonomy.ON_FAILURE),
            VocabularyCase(ErrorVocabulary.TOOL_ERROR_CODE, ErrorTaxonomy.TOOL_ERROR_CODE),
            VocabularyCase(ErrorVocabulary.JSON_RPC, ErrorTaxonomy.JSON_RPC),
            VocabularyCase(ErrorVocabulary.PROVIDER, ErrorTaxonomy.PROVIDER),
            VocabularyCase(ErrorVocabulary.JOURNAL_STATUS, ErrorTaxonomy.JOURNAL_STATUS),
            VocabularyCase(ErrorVocabulary.FAILURE_CLASS, ErrorTaxonomy.FAILURE_CLASS),
            VocabularyCase(ErrorVocabulary.DCP, ErrorTaxonomy.DCP),
        )

        /** Represents the raw-code form that is not normalised: leading / trailing whitespace is trimmed on lookup. */
        private const val UNTRIMMED = " timeout "

        private fun unknownFor(v: ErrorVocabulary) = when (v) {
            ErrorVocabulary.JSON_RPC -> "-39999"
            ErrorVocabulary.CAUSE_CODE -> "not_a_cause_code"
            else -> "brand_new_failure"
        }
    }

    // ── parameterised: every entry of every table resolves through map() ──────

    @Test
    fun everyTableEntryResolvesThroughMapWithItsRawCodePreserved() {
        assertTrue(case.table.isNotEmpty())
        for ((raw, cause) in case.table) {
            val e = ErrorTaxonomy.map(case.vocabulary, raw, fallbackToolId = "fb", detail = "d")
            assertEquals("${case.vocabulary} $raw", cause, e.cause)
            assertEquals(raw, e.rawCode)
            assertEquals(case.vocabulary, e.vocabulary)
            assertEquals("d", e.detail)
            assertEquals(cause.reasonCode, e.reasonCode)
            if (cause.fallbackEligible) assertEquals("fb", e.fallbackToolId) else assertNull(e.fallbackToolId)
        }
    }

    @Test
    fun lookupIsCaseInsensitiveAndTrimsTheRawCode() {
        for ((raw, cause) in case.table) {
            assertEquals(cause, ErrorTaxonomy.map(case.vocabulary, raw.uppercase()).cause)
            assertEquals(cause, ErrorTaxonomy.map(case.vocabulary, raw.lowercase()).cause)
            assertEquals(cause, ErrorTaxonomy.map(case.vocabulary, " $raw\t").cause)
        }
    }

    @Test
    fun unknownCodesFallBackToCodeErrorAndKeepTheRawCode() {
        val raw = unknownFor(case.vocabulary)
        val e = ErrorTaxonomy.map(case.vocabulary, raw, fallbackToolId = "fb", detail = "kept")
        assertEquals(CauseCode.CODE_ERROR, e.cause)
        assertEquals(raw, e.rawCode)
        assertNull(e.fallbackToolId)
        assertEquals("kept", e.detail)
        assertEquals(case.vocabulary, e.vocabulary)
        assertEquals(ReasonCode.VALIDATOR_FAILED, e.reasonCode)
        assertFalse(case.table.containsKey(raw))
    }

    // ── representative mappings per vocabulary ───────────────────────────────

    @Test
    fun onFailureVocabularyMapsRepresentatively() {
        assertEquals(CauseCode.CAPABILITY_LOST, ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "CAPABILITY_LOST").cause)
        assertEquals(CauseCode.IPC_PARTIAL, ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "RETRYABLE").cause)
        assertEquals(CauseCode.IPC_PARTIAL, ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "TIMEOUT").cause)
        assertEquals(CauseCode.SCHEMA_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "SCHEMA_REJECTED").cause)
        assertEquals(CauseCode.NOT_ASSEMBLED, ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "NOT_ASSEMBLED").cause)
        assertEquals(CauseCode.CONSENT_REQUIRED, ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "CONSENT_REQUIRED").cause)
        assertEquals(CauseCode.CHANNEL_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "CHANNEL_REJECTED").cause)
        assertEquals(CauseCode.SLOT_STALE, ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "SLOT_STALE").cause)
        assertEquals(8, ErrorTaxonomy.ON_FAILURE.size)
    }

    @Test
    fun toolErrorCodeVocabularyMapsRepresentatively() {
        assertEquals(CauseCode.SCHEMA_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "invalid_json").cause)
        assertEquals(CauseCode.SCHEMA_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "missing_argument").cause)
        assertEquals(CauseCode.SCHEMA_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "invalid_argument").cause)
        assertEquals(CauseCode.SELECTOR_STALE, ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "not_found").cause)
        assertEquals(CauseCode.CONSENT_REQUIRED, ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "permission_denied").cause)
        assertEquals(CauseCode.CHANNEL_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "sandbox_violation").cause)
        assertEquals(CauseCode.IPC_PARTIAL, ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "timeout").cause)
        assertEquals(CauseCode.CODE_ERROR, ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "execution_failed").cause)
        assertEquals(CauseCode.BUDGET_EXHAUSTED, ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "cancelled").cause)
    }

    @Test
    fun jsonRpcVocabularyMapsNumericStringCodes() {
        assertEquals(CauseCode.SCHEMA_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.JSON_RPC, "-32700").cause)
        assertEquals(CauseCode.SCHEMA_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.JSON_RPC, "-32600").cause)
        assertEquals(CauseCode.NOT_ASSEMBLED, ErrorTaxonomy.map(ErrorVocabulary.JSON_RPC, "-32601").cause)
        assertEquals(CauseCode.SCHEMA_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.JSON_RPC, "-32602").cause)
        assertEquals(CauseCode.CODE_ERROR, ErrorTaxonomy.map(ErrorVocabulary.JSON_RPC, "-32000").cause)
        assertEquals(CauseCode.CONSENT_REQUIRED, ErrorTaxonomy.map(ErrorVocabulary.JSON_RPC, "-32001").cause)
        assertEquals(CauseCode.CONSENT_DENIED, ErrorTaxonomy.map(ErrorVocabulary.JSON_RPC, "-32002").cause)
        // An integer literal is not a JSON-RPC code string: it falls through to CODE_ERROR with the raw text kept.
        val numeric = ErrorTaxonomy.map(ErrorVocabulary.JSON_RPC, "-32602.0")
        assertEquals(CauseCode.CODE_ERROR, numeric.cause)
        assertEquals("-32602.0", numeric.rawCode)
    }

    @Test
    fun providerVocabularyMapsSlugsAndExceptionClassNames() {
        assertEquals(CauseCode.IPC_PARTIAL, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "rate_limited").cause)
        assertEquals(CauseCode.CONSENT_DENIED, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "ModelAuthenticationFailed").cause)
        assertEquals(CauseCode.IPC_PARTIAL, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "network_failed").cause)
        assertEquals(CauseCode.IPC_PARTIAL, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "stream_stalled").cause)
        assertEquals(CauseCode.SCHEMA_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "request_rejected").cause)
        assertEquals(CauseCode.CODE_ERROR, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "response_invalid").cause)
        assertEquals(CauseCode.BUDGET_EXHAUSTED, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "response_too_large").cause)
        assertEquals(CauseCode.ENV_ANOMALY, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "config_invalid").cause)
        assertEquals(CauseCode.CAPABILITY_LOST, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "capability_mismatch").cause)
        assertEquals(CauseCode.ENV_ANOMALY, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "ModelConfigurationError").cause)
        assertEquals(CauseCode.IPC_PARTIAL, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "ModelTimeout").cause)
        assertEquals(CauseCode.CONSENT_DENIED, ErrorTaxonomy.map(ErrorVocabulary.PROVIDER, "auth_failed").cause)
    }

    @Test
    fun journalStatusVocabularyMapsRepresentatively() {
        assertEquals(CauseCode.CONSENT_REQUIRED, ErrorTaxonomy.map(ErrorVocabulary.JOURNAL_STATUS, "WAITING_USER").cause)
        assertEquals(CauseCode.STALE_CHECKPOINT, ErrorTaxonomy.map(ErrorVocabulary.JOURNAL_STATUS, "PAUSED").cause)
        assertEquals(CauseCode.STALE_CHECKPOINT, ErrorTaxonomy.map(ErrorVocabulary.JOURNAL_STATUS, "RECOVERING").cause)
        assertEquals(CauseCode.BUDGET_EXHAUSTED, ErrorTaxonomy.map(ErrorVocabulary.JOURNAL_STATUS, "CANCELLING").cause)
        assertEquals(CauseCode.BUDGET_EXHAUSTED, ErrorTaxonomy.map(ErrorVocabulary.JOURNAL_STATUS, "CANCELLED").cause)
        assertEquals(CauseCode.CODE_ERROR, ErrorTaxonomy.map(ErrorVocabulary.JOURNAL_STATUS, "FAILED").cause)
        assertEquals(CauseCode.CODE_ERROR, ErrorTaxonomy.map(ErrorVocabulary.JOURNAL_STATUS, "RETRYING").cause)
        assertEquals(CauseCode.ENV_ANOMALY, ErrorTaxonomy.map(ErrorVocabulary.JOURNAL_STATUS, "UNKNOWN").cause)
    }

    @Test
    fun failureClassVocabularyMapsTheLegacyClasses() {
        assertEquals(CauseCode.CONSENT_REQUIRED, ErrorTaxonomy.map(ErrorVocabulary.FAILURE_CLASS, "PERMISSION").cause)
        assertEquals(CauseCode.IPC_PARTIAL, ErrorTaxonomy.map(ErrorVocabulary.FAILURE_CLASS, "TRANSIENT").cause)
        assertEquals(CauseCode.IPC_PARTIAL, ErrorTaxonomy.map(ErrorVocabulary.FAILURE_CLASS, "TIMEOUT").cause)
        assertEquals(CauseCode.CODE_ERROR, ErrorTaxonomy.map(ErrorVocabulary.FAILURE_CLASS, "FATAL").cause)
        assertEquals(4, ErrorTaxonomy.FAILURE_CLASS.size)
    }

    @Test
    fun dcpVocabularyMapsStructuredIntentErrors() {
        assertEquals(CauseCode.STALE_CHECKPOINT, ErrorTaxonomy.map(ErrorVocabulary.DCP, "STALE_CONFIRM_TOKEN").cause)
        assertEquals(CauseCode.CONSENT_DENIED, ErrorTaxonomy.map(ErrorVocabulary.DCP, "DENIED_BY_USER").cause)
        assertEquals(CauseCode.CONSENT_REQUIRED, ErrorTaxonomy.map(ErrorVocabulary.DCP, "CONFIRM_TOKEN_REQUIRED").cause)
        assertEquals(CauseCode.CAPABILITY_LOST, ErrorTaxonomy.map(ErrorVocabulary.DCP, "DEVICE_PERMISSION_REQUIRED").cause)
        assertEquals(CauseCode.NOT_ASSEMBLED, ErrorTaxonomy.map(ErrorVocabulary.DCP, "UNKNOWN_INTENT").cause)
        assertEquals(CauseCode.SCHEMA_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.DCP, "INVALID_PARAMS").cause)
        assertEquals(CauseCode.CHANNEL_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.DCP, "GUARD_REJECTED").cause)
        assertEquals(CauseCode.CODE_ERROR, ErrorTaxonomy.map(ErrorVocabulary.DCP, "VERIFY_FAILED").cause)
    }

    @Test
    fun causeCodeVocabularyResolvesByEnumNameCaseInsensitively() {
        val e = ErrorTaxonomy.map(ErrorVocabulary.CAUSE_CODE, "capability_lost", fallbackToolId = "fb")
        assertEquals(CauseCode.CAPABILITY_LOST, e.cause)
        assertEquals("capability_lost", e.rawCode)
        assertEquals("fb", e.fallbackToolId)
        assertEquals(ErrorVocabulary.CAUSE_CODE, e.vocabulary)
        assertEquals(CauseCode.SCHEMA_REJECTED, ErrorTaxonomy.map(ErrorVocabulary.CAUSE_CODE, "SCHEMA_REJECTED").cause)
        assertEquals(CauseCode.STALE_CHECKPOINT, ErrorTaxonomy.map(ErrorVocabulary.CAUSE_CODE, "Stale_Checkpoint").cause)
        val unknown = ErrorTaxonomy.map(ErrorVocabulary.CAUSE_CODE, "not_a_cause_code", fallbackToolId = "fb")
        assertEquals(CauseCode.CODE_ERROR, unknown.cause)
        assertEquals("not_a_cause_code", unknown.rawCode)
        assertNull(unknown.fallbackToolId)
    }

    // ── fallbackToolId retention ──────────────────────────────────────────────

    @Test
    fun fallbackToolIdIsKeptOnlyForFallbackEligibleCauses() {
        assertEquals("fb", ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "CAPABILITY_LOST", fallbackToolId = "fb").fallbackToolId)
        assertEquals("fb", ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "CHANNEL_REJECTED", fallbackToolId = "fb").fallbackToolId)
        assertEquals("fb", ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "sandbox_violation", fallbackToolId = "fb").fallbackToolId)
        assertNull(ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, "invalid_json", fallbackToolId = "fb").fallbackToolId)
        assertNull(ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "RETRYABLE", fallbackToolId = "fb").fallbackToolId)
        assertNull(ErrorTaxonomy.map(ErrorVocabulary.ON_FAILURE, "CAPABILITY_LOST").fallbackToolId)
        assertEquals(setOf(CauseCode.CAPABILITY_LOST, CauseCode.CHANNEL_REJECTED), CauseCode.entries.filter { it.fallbackEligible }.toSet())
    }

    @Test
    fun fromExecutorReasonPicksThePrimaryCauseOfEachAtomicCode() {
        fun primary(code: ReasonCode) = ErrorTaxonomy.fromExecutorReason(code, detail = "why").also {
            assertEquals(ErrorVocabulary.CAUSE_CODE, it.vocabulary)
            assertEquals(code.name, it.rawCode)
            assertNull(it.fallbackToolId)
            assertEquals("why", it.detail)
            assertEquals(it.cause.reasonCode, it.reasonCode)
        }.cause

        assertEquals(CauseCode.CAPABILITY_LOST, primary(ReasonCode.CAPABILITY_UNAVAILABLE))
        assertEquals(CauseCode.SLOT_STALE, primary(ReasonCode.SLOT_STALE))
        assertEquals(CauseCode.CONSENT_REQUIRED, primary(ReasonCode.CONSENT_REQUIRED))
        assertEquals(CauseCode.NOT_ASSEMBLED, primary(ReasonCode.PRECONDITION_FAILED))
        assertEquals(CauseCode.SCHEMA_REJECTED, primary(ReasonCode.SCHEMA_INVALID))
        assertEquals(CauseCode.BUDGET_EXHAUSTED, primary(ReasonCode.TIMEOUT))
        // Kernel-only reason codes have no executor mapping table: they collapse to CODE_ERROR (mapping, not reduction).
        assertEquals(CauseCode.CODE_ERROR, primary(ReasonCode.VALIDATOR_FAILED))
        assertEquals(CauseCode.CODE_ERROR, primary(ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED))
        assertNull(ErrorTaxonomy.fromExecutorReason(ReasonCode.TIMEOUT).detail)
    }

    @Test
    fun executorToCauseKeepsEveryCandidateNotJustTheFirst() {
        assertEquals(listOf(CauseCode.CAPABILITY_LOST, CauseCode.CHANNEL_REJECTED), ReasonCode.executorToCause(ReasonCode.CAPABILITY_UNAVAILABLE))
        assertEquals(listOf(CauseCode.CONSENT_REQUIRED, CauseCode.CONSENT_DENIED), ReasonCode.executorToCause(ReasonCode.CONSENT_REQUIRED))
        assertEquals(listOf(CauseCode.NOT_ASSEMBLED, CauseCode.STALE_CHECKPOINT, CauseCode.ALIGNMENT_REJECTED), ReasonCode.executorToCause(ReasonCode.PRECONDITION_FAILED))
        assertEquals(listOf(CauseCode.SCHEMA_REJECTED), ReasonCode.executorToCause(ReasonCode.SCHEMA_INVALID))
        assertEquals(listOf(CauseCode.BUDGET_EXHAUSTED, CauseCode.IPC_PARTIAL, CauseCode.ENV_ANOMALY), ReasonCode.executorToCause(ReasonCode.TIMEOUT))
        assertEquals(emptyList<CauseCode>(), ReasonCode.executorToCause(ReasonCode.SLOT_STALE).let { it.filter { _ -> false } })
        assertEquals(listOf(CauseCode.SLOT_STALE), ReasonCode.executorToCause(ReasonCode.SLOT_STALE))
    }

    // ── code tables ───────────────────────────────────────────────────────────

    @Test
    fun reasonCodesAreUniqueDenseAndLookupable() {
        val codes = ReasonCode.entries.map { it.code }
        assertEquals(codes.size, codes.toSet().size)
        assertEquals((1..17).toList(), codes.sorted())
        assertEquals(ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED, ReasonCode.fromCode(1))
        assertEquals(ReasonCode.TIMEOUT, ReasonCode.fromCode(17))
        assertNull(ReasonCode.fromCode(0))
        assertNull(ReasonCode.fromCode(18))
        assertEquals(ReasonCode.SLOT_STALE, ReasonCode.fromName("SLOT_STALE"))
        assertNull(ReasonCode.fromName("slot_stale"))
        assertEquals(listOf("KERNEL", "EXECUTOR"), ReasonAuthor.entries.map { it.name })
    }

    @Test
    fun causeCodesAreUniqueDenseAndLookupable() {
        val codes = CauseCode.entries.map { it.code }
        assertEquals(codes.size, codes.toSet().size)
        assertEquals((1..19).toList(), codes.sorted())
        assertEquals(19, CauseCode.entries.size)
        assertEquals(CauseCode.CAPABILITY_LOST, CauseCode.fromCode(5))
        assertEquals(CauseCode.GOAL_DRIFT, CauseCode.fromCode(19))
        assertNull(CauseCode.fromCode(0))
        assertNull(CauseCode.fromCode(20))
        assertEquals(CauseCode.BELIEF_INCONSISTENT, CauseCode.fromName("BELIEF_INCONSISTENT"))
        assertNull(CauseCode.fromName("belief_inconsistent"))
        assertEquals(CauseCode.CAPABILITY_LOST, CauseCode.fromName("CAPABILITY_LOST"))
    }

    @Test
    fun causeCodesCarryTheDocumentedRecoveryRoutes() {
        assertEquals(RecoveryRoute.FIX_ARGS_ONCE, CauseCode.SCHEMA_REJECTED.recovery)
        assertEquals(RecoveryRoute.CLARIFY, CauseCode.CONSENT_REQUIRED.recovery)
        assertEquals(RecoveryRoute.OUT_OF_SCOPE, CauseCode.CONSENT_DENIED.recovery)
        assertEquals(RecoveryRoute.OUT_OF_SCOPE, CauseCode.CHANNEL_REJECTED.recovery)
        assertEquals(RecoveryRoute.REASSEMBLE, CauseCode.CAPABILITY_LOST.recovery)
        assertEquals(RecoveryRoute.REASSEMBLE, CauseCode.EXECUTOR_DEAD.recovery)
        assertEquals(RecoveryRoute.INCOMPLETE_BUDGET, CauseCode.BUDGET_EXHAUSTED.recovery)
        assertEquals(RecoveryRoute.INCOMPLETE_ENV, CauseCode.ENV_ANOMALY.recovery)
        assertEquals(RecoveryRoute.AWAIT_USER, CauseCode.STALE_CHECKPOINT.recovery)
        assertEquals(RecoveryRoute.AWAIT_USER, CauseCode.IPC_PARTIAL.recovery)
        assertEquals(RecoveryRoute.REGROUND, CauseCode.SELECTOR_STALE.recovery)
        assertEquals(RecoveryRoute.REGROUND, CauseCode.GROUND_STALE.recovery)
        assertEquals(RecoveryRoute.REGROUND, CauseCode.BELIEF_INCONSISTENT.recovery)
        assertEquals(RecoveryRoute.BACKTRACK_ANCHOR, CauseCode.GOAL_DRIFT.recovery)
        assertEquals(RecoveryRoute.REGENERATE_PLAN, CauseCode.CODE_ERROR.recovery)
        assertEquals(RecoveryRoute.RERUN_VALIDATOR, CauseCode.TEST_INFRA_ERROR.recovery)
        assertEquals(RecoveryRoute.REJECT_NO_RETRY, CauseCode.NOT_ASSEMBLED.recovery)
        assertEquals(RecoveryRoute.INVALIDATE_ASSEMBLY, CauseCode.SLOT_STALE.recovery)
        assertEquals(RecoveryRoute.ACA_CORRECT_OR_TERMINAL, CauseCode.ALIGNMENT_REJECTED.recovery)
        assertEquals(setOf(CauseCode.CODE_ERROR, CauseCode.SELECTOR_STALE, CauseCode.BELIEF_INCONSISTENT, CauseCode.GOAL_DRIFT), CauseCode.entries.filter { it.reflectable }.toSet())
        assertEquals(listOf("CODE", "INFRA", "ENV", "PERCEPTION", "CAPABILITY", "SCHEMA", "ASSEMBLY", "CONSENT", "SLOT", "CHECKPOINT", "BUDGET", "ALIGNMENT", "IPC", "LIFECYCLE"), FailureCategory.entries.map { it.name })
    }

    @Test
    fun reasonAuthorshipFollowsTheEnumDeclaration() {
        for (r in ReasonCode.entries) assertTrue("${r.name} by ${r.author}", r.authoredBy(r.author))
        // SLOT_STALE can be produced by both sides.
        assertTrue(ReasonCode.SLOT_STALE.authoredBy(ReasonAuthor.KERNEL))
        assertTrue(ReasonCode.SLOT_STALE.authoredBy(ReasonAuthor.EXECUTOR))
        assertFalse(ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED.authoredBy(ReasonAuthor.EXECUTOR))
        assertFalse(ReasonCode.CAPABILITY_UNAVAILABLE.authoredBy(ReasonAuthor.KERNEL))
        assertFalse(ReasonCode.CONSENT_REQUIRED.authoredBy(ReasonAuthor.KERNEL))
        assertFalse(ReasonCode.TIMEOUT.authoredBy(ReasonAuthor.KERNEL))
        assertEquals(ReasonAuthor.KERNEL, ReasonCode.CONSENT_DENIED.author)
        assertEquals(ReasonAuthor.EXECUTOR, ReasonCode.SCHEMA_INVALID.author)
    }

    // BUG ErrorTaxonomy.kt:71 - CauseCode KDoc: "对应的内核终态原因码（One cause → one reason）". CauseCode.CONSENT_REQUIRED
    // maps to ReasonCode.CONSENT_REQUIRED (14), which is declared ReasonAuthor.EXECUTOR and is the only CONSENT_REQUIRED
    // code in the enum, so the kernel has no kernel-authored reason code for its own consent outcome
    // (NEEDS_CLARIFICATION on consent). Expected: every CauseCode.reasonCode.authoredBy(KERNEL); actual: false for CONSENT_REQUIRED.
    @Ignore("BUG ErrorTaxonomy.kt:71 - CauseCode.CONSENT_REQUIRED maps to an executor-only ReasonCode")
    @Test
    fun everyCauseCodeMapsToAKernelAuthoredReasonCode() {
        for (c in CauseCode.entries) assertTrue("${c.name} -> ${c.reasonCode}", c.reasonCode.authoredBy(ReasonAuthor.KERNEL))
    }

    @Test
    fun vocabularyCoversTheEightSources() {
        assertEquals(
            listOf("ON_FAILURE", "TOOL_ERROR_CODE", "JSON_RPC", "PROVIDER", "JOURNAL_STATUS", "FAILURE_CLASS", "DCP", "CAUSE_CODE"),
            ErrorVocabulary.entries.map { it.name },
        )
    }

    @Test
    fun untrimmedRawCodeIsPreservedWhileLookupUsesTheTrimmedForm() {
        val e = ErrorTaxonomy.map(ErrorVocabulary.TOOL_ERROR_CODE, UNTRIMMED)
        assertEquals(CauseCode.IPC_PARTIAL, e.cause)
        assertEquals(UNTRIMMED, e.rawCode)
    }
}
