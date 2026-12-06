package com.arox.agent.core.mcode.journal

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.contract.AuthoritativeSources
import com.arox.agent.core.mcode.contract.ModelCallRecord
import com.arox.agent.core.mcode.contract.Purpose
import com.arox.agent.core.mcode.contract.ResumeBundle
import com.arox.agent.core.mcode.contract.RunUsage
import com.arox.agent.core.mcode.contract.TraceEvent
import com.arox.agent.core.mcode.contract.TraceKind
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ReplayCheck] 测试——Python `mcode_contracts/tests/run_all.py` Q-07 场景的夹具移植
 * （卷04 A4-6 / A4-7 重放六不变量 + 回执唯一 / 记录数对齐 / usage null 策略 / reflection 保持 / 重放非重做）。
 *
 * 夹具与 Python 同形：trace e-1 model_call(fp-1) / e-2 tool_call(rc-1) / e-3 observation(reflection_used=1)，
 * model record mcr-1（NOT_PROVIDED usage），tool record rc-1，bundle 的 pruned_hash 由 [ReplayCheck.canonicalHash] 算出。
 * 每个负例只改动一个维度，断言「恰好该项失败」。
 */
class ReplayCheckTest {

    private val toolRecords = listOf(ReplayToolRecord(idempotencyKey = "rc-1", receiptId = "rc-1", ok = true))

    private fun modelCallEvent(eventId: String = "e-1", fingerprint: String? = "fp-1", recordedAt: String = "2026-12-05T09:12:03+08:00") =
        ReplayTraceEvent(
            eventId = eventId, kind = ReplayTraceEvent.KIND_MODEL_CALL, step = 1,
            requestFingerprint = fingerprint, recordedAt = recordedAt,
        )

    private fun toolCallEvent(eventId: String = "e-2", key: String? = "rc-1", recordedAt: String = "2026-12-05T09:12:04+08:00") =
        ReplayTraceEvent(
            eventId = eventId, kind = ReplayTraceEvent.KIND_TOOL_CALL, step = 2,
            idempotencyKey = key, recordedAt = recordedAt,
        )

    private fun observationEvent(
        eventId: String = "e-3",
        recordedAt: String = "2026-12-05T09:12:05+08:00",
        reflectionUsed: Int? = 1,
        freshObservation: Boolean? = null,
        randomSeed: String? = null,
    ) = ReplayTraceEvent(
        eventId = eventId, kind = ReplayTraceEvent.KIND_OBSERVATION, step = 3, recordedAt = recordedAt,
        reflectionUsed = reflectionUsed, freshObservation = freshObservation, randomSeed = randomSeed,
    )

    /** Python Q-07 trace 夹具。 */
    private fun q07Trace() = listOf(modelCallEvent(), toolCallEvent(), observationEvent())

    /** Python Q-07 model_records[0]（NULL_USAGE）。 */
    private fun modelRecord(fingerprint: String = "fp-1", usage: RunUsage = RunUsage.NOT_PROVIDED, recordId: String = "mcr-1") =
        ModelCallRecord(
            recordId = recordId, callId = "mc-1", runId = "run-1", step = 1, purpose = Purpose.PRIMARY,
            provider = "openai_like", requestFingerprint = fingerprint, responseRawRef = "blob://$recordId",
            thinkingSignaturePresent = false, finishReason = "tool_calls", runUsage = usage, latencyMs = 812,
        )

    /** Python Q-07 bundle，pruned_hash 与 Python 一样由 trace 自身算出。 */
    private fun bundle(
        trace: List<ReplayTraceEvent>,
        reflectionUsed: Int = 1,
        receipts: List<String> = listOf("rc-1"),
        prunedHash: String = ReplayCheck.canonicalHash(trace),
    ) = ResumeBundle(
        resumeId = "rb-42", runId = "run-1", checkpointSeq = 3,
        authoritativeSources = AuthoritativeSources(
            journalRef = "TaskJournal@chk-3",
            fullTraceRef = "trace://run-1?from=0&to=3",
            prunedHash = prunedHash,
        ),
        assemblyVersion = "asm-9@v17", planEpoch = 17,
        pendingConsents = emptyList(), verifiedArtifacts = emptyList(),
        reflectionUsed = reflectionUsed, receiptIdsCommitted = receipts,
    )

    private fun failingIds(report: ReplayReport): List<String> = report.checks.filter { !it.ok }.map { it.id }

    @Test
    fun `Q-07 fixture passes all twelve checks with zero new calls and side effects`() {
        val trace = q07Trace()
        val report = ReplayCheck.check(bundle(trace), trace, listOf(modelRecord()), toolRecords)

        assertEquals(ReplayCheck.CHECK_IDS, report.checks.map { it.id })
        assertEquals(
            listOf(
                "I1_pure_nodes", "I2_logical_time_from_records", "I3_model_fingerprint_cached", "I4_tool_idempotency_cached",
                "I5_no_device_redump", "I6_pruned_hash_boundary", "receipt_id_unique", "model_record_count_matches_calls",
                "tool_record_count_matches_calls", "usage_null_policy", "reflection_used_preserved", "replay_is_not_redo",
            ),
            report.checks.map { it.id },
        )
        assertTrue(report.checks.all { it.ok })
        assertTrue(report.allPass)
        assertEquals(ReplayCounters(newModelCalls = 0, newSideEffects = 0), report.counters)
        assertEquals(ReplayCheck.canonicalHash(trace), report.computedPrunedHash)
        assertTrue(ReplayCheck.traceHashMatches(trace, report.computedPrunedHash))
    }

    @Test
    fun `missing request fingerprint fails I3 and counts one new model call`() {
        val noFingerprint = listOf(modelCallEvent(fingerprint = null), toolCallEvent(), observationEvent())
        val report = ReplayCheck.check(bundle(noFingerprint), noFingerprint, listOf(modelRecord()), toolRecords)
        assertEquals(listOf(ReplayCheck.I3_MODEL_FINGERPRINT_CACHED), failingIds(report))
        assertFalse(report.allPass)
        assertEquals(1, report.counters.newModelCalls)
        assertEquals(0, report.counters.newSideEffects)

        // 指纹对不上缓存（fp-2 vs fp-1）同样视为未命中。
        val otherFingerprint = listOf(modelCallEvent(fingerprint = "fp-2"), toolCallEvent(), observationEvent())
        val report2 = ReplayCheck.check(bundle(otherFingerprint), otherFingerprint, listOf(modelRecord()), toolRecords)
        assertEquals(listOf(ReplayCheck.I3_MODEL_FINGERPRINT_CACHED), failingIds(report2))
        assertEquals(1, report2.counters.newModelCalls)
    }

    @Test
    fun `wall clock read or random seed in the trace fails I1 pure nodes`() {
        val wallClock = listOf(modelCallEvent().copy(wallClockRead = true), toolCallEvent(), observationEvent())
        val report = ReplayCheck.check(bundle(wallClock), wallClock, listOf(modelRecord()), toolRecords)
        assertEquals(listOf(ReplayCheck.I1_PURE_NODES), failingIds(report))
        assertFalse(report.allPass)

        val seeded = listOf(modelCallEvent(), toolCallEvent(), observationEvent(randomSeed = "seed-7"))
        val report2 = ReplayCheck.check(bundle(seeded), seeded, listOf(modelRecord()), toolRecords)
        assertEquals(listOf(ReplayCheck.I1_PURE_NODES), failingIds(report2))

        // 显式 false / null 都合法。
        val explicitFalse = listOf(modelCallEvent().copy(wallClockRead = false), toolCallEvent(), observationEvent(randomSeed = null))
        assertTrue(ReplayCheck.check(bundle(explicitFalse), explicitFalse, listOf(modelRecord()), toolRecords).allPass)
    }

    @Test
    fun `blank recorded_at fails I2 logical time`() {
        val blank = listOf(modelCallEvent(recordedAt = ""), toolCallEvent(), observationEvent())
        val report = ReplayCheck.check(bundle(blank), blank, listOf(modelRecord()), toolRecords)
        assertEquals(listOf(ReplayCheck.I2_LOGICAL_TIME_FROM_RECORDS), failingIds(report))

        val spaces = listOf(modelCallEvent(), toolCallEvent(recordedAt = "   "), observationEvent())
        assertEquals(listOf(ReplayCheck.I2_LOGICAL_TIME_FROM_RECORDS), failingIds(ReplayCheck.check(bundle(spaces), spaces, listOf(modelRecord()), toolRecords)))
    }

    @Test
    fun `fresh device observation during replay fails I5 no redump`() {
        val redumped = listOf(modelCallEvent(), toolCallEvent(), observationEvent(freshObservation = true))
        val report = ReplayCheck.check(bundle(redumped), redumped, listOf(modelRecord()), toolRecords)
        assertEquals(listOf(ReplayCheck.I5_NO_DEVICE_REDUMP), failingIds(report))

        val cached = listOf(modelCallEvent(), toolCallEvent(), observationEvent(freshObservation = false))
        assertTrue(ReplayCheck.check(bundle(cached), cached, listOf(modelRecord()), toolRecords).allPass)
    }

    @Test
    fun `pruned hash boundary fails I6 when the trace no longer matches the committed hash`() {
        val committed = bundle(q07Trace())
        val tampered = listOf(modelCallEvent(), toolCallEvent(), observationEvent(recordedAt = "2026-12-05T09:12:06+08:00"))
        val report = ReplayCheck.check(committed, tampered, listOf(modelRecord()), toolRecords)
        assertEquals(listOf(ReplayCheck.I6_PRUNED_HASH_BOUNDARY), failingIds(report))
        assertEquals(ReplayCheck.canonicalHash(tampered), report.computedPrunedHash)
        assertFalse(ReplayCheck.traceHashMatches(tampered, committed.authoritativeSources.prunedHash))
        assertTrue(ReplayCheck.traceHashMatches(q07Trace(), committed.authoritativeSources.prunedHash))
    }

    @Test
    fun `reflection_used mismatch fails the preservation check`() {
        val trace = q07Trace()
        val report = ReplayCheck.check(bundle(trace, reflectionUsed = 0), trace, listOf(modelRecord()), toolRecords)
        assertEquals(listOf(ReplayCheck.REFLECTION_USED_PRESERVED), failingIds(report))

        // trace 末尾没有 reflection_used 时以 bundle 值自比，恒成立。
        val noFlag = listOf(modelCallEvent(), toolCallEvent())
        assertTrue(ReplayCheck.check(bundle(noFlag, reflectionUsed = 1), noFlag, listOf(modelRecord()), toolRecords).allPass)
        assertTrue(ReplayCheck.check(bundle(noFlag, reflectionUsed = 0), noFlag, listOf(modelRecord()), toolRecords).allPass)
    }

    @Test
    fun `duplicate receipt ids fail uniqueness`() {
        val trace = q07Trace()
        val report = ReplayCheck.check(bundle(trace, receipts = listOf("rc-1", "rc-1")), trace, listOf(modelRecord()), toolRecords)
        assertEquals(listOf(ReplayCheck.RECEIPT_ID_UNIQUE), failingIds(report))
        assertTrue(ReplayCheck.check(bundle(trace, receipts = listOf("rc-1", "rc-2")), trace, listOf(modelRecord()), toolRecords).allPass)
    }

    @Test
    fun `record count mismatches fail the count checks and replay_is_not_redo`() {
        val trace = q07Trace()

        val missingToolRecord = ReplayCheck.check(bundle(trace), trace, listOf(modelRecord()), emptyList())
        assertEquals(
            listOf(ReplayCheck.I4_TOOL_IDEMPOTENCY_CACHED, ReplayCheck.TOOL_RECORD_COUNT_MATCHES_CALLS, ReplayCheck.REPLAY_IS_NOT_REDO),
            failingIds(missingToolRecord),
        )
        assertEquals(ReplayCounters(0, 1), missingToolRecord.counters)

        val extraModelRecord = ReplayCheck.check(bundle(trace), trace, listOf(modelRecord(), modelRecord(recordId = "mcr-2")), toolRecords)
        assertEquals(listOf(ReplayCheck.MODEL_RECORD_COUNT_MATCHES_CALLS), failingIds(extraModelRecord))
    }

    @Test
    fun `usage tokens with usage_complete false or missing raw with usage_complete true fail the null policy`() {
        val trace = q07Trace()
        val zeroedButIncomplete = RunUsage(usageComplete = false, inputTokens = 0)
        val report = ReplayCheck.check(bundle(trace), trace, listOf(modelRecord(usage = zeroedButIncomplete)), toolRecords)
        assertEquals(listOf(ReplayCheck.USAGE_NULL_POLICY), failingIds(report))

        val completeWithoutRaw = RunUsage(usageComplete = true)
        val report2 = ReplayCheck.check(bundle(trace), trace, listOf(modelRecord(usage = completeWithoutRaw)), toolRecords)
        assertEquals(listOf(ReplayCheck.USAGE_NULL_POLICY), failingIds(report2))

        val completeWithRaw = RunUsage(usageComplete = true, usageRaw = JsonObject(emptyMap()), inputTokens = 12, outputTokens = 34)
        assertTrue(ReplayCheck.check(bundle(trace), trace, listOf(modelRecord(usage = completeWithRaw)), toolRecords).allPass)
    }

    @Test
    fun `replay against caches yields zero new calls and zero side effects`() {
        assertEquals(ReplayCounters(0, 0), ReplayCheck.replay(q07Trace(), listOf(modelRecord()), toolRecords))
        assertEquals(ReplayCounters(1, 1), ReplayCheck.replay(q07Trace(), emptyList(), emptyList()))
        assertEquals(ReplayCounters(1, 0), ReplayCheck.replay(q07Trace(), emptyList(), toolRecords))
        assertEquals(ReplayCounters(0, 1), ReplayCheck.replay(q07Trace(), listOf(modelRecord()), emptyList()))

        // 重复重放不会累积「新调用」；phase / observation 事件永不计数。
        repeat(3) { assertEquals(ReplayCounters(0, 0), ReplayCheck.replay(q07Trace(), listOf(modelRecord()), toolRecords)) }
        val phaseOnly = listOf(ReplayTraceEvent(eventId = "e-0", kind = ReplayTraceEvent.KIND_PHASE, step = 0, recordedAt = "2026-12-05T09:12:00+08:00"))
        assertEquals(ReplayCounters(0, 0), ReplayCheck.replay(phaseOnly, emptyList(), emptyList()))

        // 两条 model_call 共用同一指纹：一条记录即可全部命中。
        val twice = listOf(modelCallEvent(), modelCallEvent(eventId = "e-1b"), toolCallEvent(), observationEvent())
        assertEquals(ReplayCounters(0, 0), ReplayCheck.replay(twice, listOf(modelRecord()), toolRecords))
    }

    @Test
    fun `canonical hash is stable, prefixed and sensitive to every event`() {
        val trace = q07Trace()
        val hash = ReplayCheck.canonicalHash(trace)
        assertEquals(hash, ReplayCheck.canonicalHash(q07Trace()))
        assertTrue(hash.startsWith("sha256:"))
        assertEquals("sha256:".length + 64, hash.length)

        assertNotEquals(hash, ReplayCheck.canonicalHash(trace.drop(1)))
        assertNotEquals(hash, ReplayCheck.canonicalHash(trace.reversed()))
        assertNotEquals(
            hash,
            ReplayCheck.canonicalHash(listOf(modelCallEvent(recordedAt = "2026-12-05T09:12:03.500+08:00"), toolCallEvent(), observationEvent())),
        )

        // 与规范定义逐字一致：strict 编码（null 显式）→ 键排序规范形 → sha256:<hex>。
        val manual = RkJson.hashRef(RkJson.canonical(RkJson.strict.encodeToJsonElement(ListSerializer(ReplayTraceEvent.serializer()), trace)))
        assertEquals(manual, hash)
        assertTrue(ReplayCheck.traceHashMatches(trace, hash))
        assertFalse(ReplayCheck.traceHashMatches(trace, hash.dropLast(1) + (if (hash.last() == '0') '1' else '0')))
        assertFalse(ReplayCheck.traceHashMatches(trace, hash.removePrefix("sha256:")))
    }

    @Test
    fun `replay trace events serialize with snake_case keys and explicit nulls`() {
        val json = RkJson.strict.encodeToString(ReplayTraceEvent.serializer(), modelCallEvent())
        val obj = RkJson.parseObject(json)
        assertEquals(
            setOf(
                "event_id", "kind", "step", "request_fingerprint", "idempotency_key", "recorded_at",
                "fresh_observation", "reflection_used", "wall_clock_read", "random_seed",
            ),
            obj.keys,
        )
        assertEquals("\"fp-1\"", RkJson.encode(obj.getValue("request_fingerprint")))
        assertTrue(obj.getValue("wall_clock_read") is JsonNull)
        assertEquals("null", RkJson.encode(obj.getValue("random_seed")))

        // lenient 往返不改变哈希（null 显式写出，缺省键读回为 null）。
        val decoded = RkJson.lenient.decodeFromString(ReplayTraceEvent.serializer(), json)
        assertEquals(modelCallEvent(), decoded)
        assertEquals(ReplayCheck.canonicalHash(listOf(modelCallEvent())), ReplayCheck.canonicalHash(listOf(decoded)))

        val toolJson = RkJson.strict.encodeToString(ReplayToolRecord.serializer(), toolRecords[0])
        assertEquals("""{"idempotency_key":"rc-1","receipt_id":"rc-1","ok":true}""", toolJson)
        assertEquals(toolRecords[0], RkJson.strict.decodeFromString(ReplayToolRecord.serializer(), toolJson))
    }

    @Test
    fun `replay trace event projects a TraceEvent and maps a missing recorded_at to blank`() {
        val event = TraceEvent(
            eventId = "e-2", runId = "run-1", taskId = "task-1", step = 2, kind = TraceKind.tool_call,
            idempotencyKey = "rc-1", recordedAt = "2026-12-05T09:12:04+08:00", reflectionUsed = 1, freshObservation = false,
        )
        val projected = ReplayTraceEvent.from(event)
        assertEquals("tool_call", projected.kind)
        assertEquals("rc-1", projected.idempotencyKey)
        assertEquals(2, projected.step)
        assertEquals(1, projected.reflectionUsed)
        assertEquals(false, projected.freshObservation)
        assertNull(projected.requestFingerprint)
        assertNull(projected.wallClockRead)
        assertNull(projected.randomSeed)

        val missingTime = listOf(ReplayTraceEvent.from(event.copy(recordedAt = null)))
        val report = ReplayCheck.check(bundle(missingTime), missingTime, emptyList(), toolRecords)
        assertEquals(listOf(ReplayCheck.I2_LOGICAL_TIME_FROM_RECORDS), failingIds(report))

        assertEquals("model_call", ReplayTraceEvent.from(event.copy(kind = TraceKind.model_call)).kind)
        assertEquals("phase", ReplayTraceEvent.from(event.copy(kind = TraceKind.phase)).kind)
        assertThrows(IllegalArgumentException::class.java) { modelCallEvent().copy(step = -1) }
    }
}
