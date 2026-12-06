package com.arox.agent.core.mcode.journal

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.contract.TraceAction
import com.arox.agent.core.mcode.contract.TraceEvent
import com.arox.agent.core.mcode.contract.TraceKind
import com.arox.agent.core.mcode.verdict.ReasonCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ReplayExport] / [ReplayLevel] 三级披露测试：STRUCTURE 只有摘要与引用，PARAMETERS 附 args，
 * CONTENT 附完整回执（含 stderr 摘录）；任何级别都不导出 consent_id 以外的同意承载内容。
 */
class ReplayLevelTest {

    private val args: JsonObject = buildJsonObject {
        put("selector", "btn_submit")
        put("attempt", 1)
    }

    private val argsDigest = RkJson.hashRef(args)

    private val failingReceipt = Observation.failure(
        receiptId = "rc-1",
        reasonCode = ReasonCode.TIMEOUT,
        durationMs = 3_000,
        exitCode = 1,
        errorKind = "TIMEOUT",
        stderrExcerpt = "waitForIdle timed out after 3000ms",
    )

    private fun envelope(runId: String = "run-1", consentId: String? = "cs-1", seq: Long = 0) =
        EventEnvelope(runId = runId, traceId = "trace-1", spanId = "span-$seq", consentId = consentId, journalSeq = seq)

    private fun toolCall(eventId: String = "e-2", runId: String = "run-1", consentId: String? = "cs-1", seq: Int = 2) = TraceEvent(
        eventId = eventId, runId = runId, taskId = "task-1", step = seq, kind = TraceKind.tool_call, consentId = consentId,
        action = TraceAction(tool = "tap", args = args), idempotencyKey = "rc-1",
    )

    private fun modelCall() = TraceEvent(
        eventId = "e-1", runId = "run-1", taskId = "task-1", step = 1, kind = TraceKind.model_call,
        requestFingerprint = "sha256:fp-1",
    )

    @Test
    fun `STRUCTURE is the default and exports only tool name, args digest and observation ref`() {
        assertEquals(ReplayLevel.STRUCTURE, ReplayLevel.DEFAULT)

        val records = ReplayExport.export(ReplayLevel.STRUCTURE, listOf(envelope(seq = 1) to toolCall()))
        val record = records.single()
        assertEquals("e-2", record.eventId)
        assertEquals(envelope(seq = 1), record.envelope)
        assertEquals("tap", record.tool)
        assertEquals(argsDigest, record.argsDigest)
        assertNull(record.args)
        assertNull(record.observation)
        assertEquals("journal://run-1/receipt/rc-1", record.observationRef)
    }

    @Test
    fun `PARAMETERS adds args but keeps the observation as a reference`() {
        val record = ReplayExport.export(ReplayLevel.PARAMETERS, listOf(envelope() to toolCall()), mapOf("rc-1" to failingReceipt)).single()
        assertEquals(args, record.args)
        assertEquals(argsDigest, record.argsDigest)
        assertNull(record.observation)
        assertEquals("journal://run-1/receipt/rc-1", record.observationRef)
    }

    @Test
    fun `CONTENT adds the full receipt observation including the stderr excerpt`() {
        val record = ReplayExport.export(ReplayLevel.CONTENT, listOf(envelope() to toolCall()), mapOf("rc-1" to failingReceipt)).single()
        assertEquals(args, record.args)
        assertEquals(argsDigest, record.argsDigest)
        assertEquals(failingReceipt, record.observation)
        assertEquals("waitForIdle timed out after 3000ms", record.observation?.stderrExcerpt)
        assertEquals("journal://run-1/receipt/rc-1", record.observationRef)

        // receipts 表里没有该回执：不臆造，只留引用。
        val noReceipt = ReplayExport.export(ReplayLevel.CONTENT, listOf(envelope() to toolCall())).single()
        assertNull(noReceipt.observation)
        assertEquals("journal://run-1/receipt/rc-1", noReceipt.observationRef)
    }

    @Test
    fun `receipt output_ref wins over the synthesized journal ref at every level`() {
        val withRef = failingReceipt.copy(outputRef = "blob://receipts/rc-1")
        for (level in ReplayLevel.entries) {
            val record = ReplayExport.export(level, listOf(envelope() to toolCall()), mapOf("rc-1" to withRef)).single()
            assertEquals("blob://receipts/rc-1", record.observationRef)
            if (level == ReplayLevel.CONTENT) assertEquals(withRef, record.observation)
        }
    }

    @Test
    fun `events without an action export metadata only`() {
        val records = ReplayExport.export(
            ReplayLevel.CONTENT,
            listOf(envelope() to modelCall(), envelope(seq = 3) to toolCall(eventId = "e-3", seq = 3)),
            mapOf("rc-1" to failingReceipt),
        )
        assertEquals(listOf("e-1", "e-3"), records.map { it.eventId })
        val model = records[0]
        assertNull(model.tool)
        assertNull(model.argsDigest)
        assertNull(model.args)
        assertNull(model.observation)
        assertNull(model.observationRef)

        val tool = records[1]
        assertEquals("tap", tool.tool)
        assertEquals(failingReceipt, tool.observation)
        assertEquals(envelope(seq = 3), tool.envelope)
        assertTrue(ReplayExport.export(ReplayLevel.STRUCTURE, emptyList()).isEmpty())
    }

    @Test
    fun `export never carries consent bearing content beyond consent_id`() {
        val record = ReplayExport.export(
            ReplayLevel.CONTENT,
            listOf(envelope(consentId = "cs-9") to toolCall(consentId = "cs-9")),
            mapOf("rc-1" to failingReceipt),
        ).single()
        val json = RkJson.strict.encodeToString(ReplayRecord.serializer(), record)
        val top = RkJson.parseObject(json)
        assertEquals(setOf("event_id", "envelope", "tool", "args_digest", "args", "observation", "observation_ref"), top.keys)
        val env = top.getValue("envelope") as JsonObject
        assertEquals(setOf("run_id", "trace_id", "span_id", "consent_id", "journal_seq"), env.keys)
        assertEquals("\"cs-9\"", RkJson.encode(env.getValue("consent_id")))
        // consent_id 只出现一次（信封内）；TraceEvent 的其它字段（usage_raw / state_belief_id 等）一律不进记录。
        assertEquals(1, Regex("cs-9").findAll(json).count())
        assertEquals(1, Regex("consent_id").findAll(json).count())
        for (absent in listOf("provider_usage_raw", "state_belief_id", "alignment_check_id", "task_id", "budget_usage")) {
            assertTrue(absent, absent !in json)
        }
    }

    @Test
    fun `envelope run_id must match the trace event run_id`() {
        assertThrows(IllegalArgumentException::class.java) {
            ReplayExport.export(ReplayLevel.STRUCTURE, listOf(envelope(runId = "run-1") to toolCall(runId = "run-2")))
        }
        assertThrows(IllegalArgumentException::class.java) { EventEnvelope(runId = "", traceId = "t", spanId = "s", journalSeq = 0) }
        assertThrows(IllegalArgumentException::class.java) { EventEnvelope(runId = "r", traceId = "t", spanId = "s", journalSeq = -1) }
    }

    @Test
    fun `levels serialize as uppercase names and records round trip under strict json`() {
        assertEquals("\"STRUCTURE\"", RkJson.strict.encodeToString(ReplayLevel.serializer(), ReplayLevel.STRUCTURE))
        assertEquals("\"PARAMETERS\"", RkJson.strict.encodeToString(ReplayLevel.serializer(), ReplayLevel.PARAMETERS))
        assertEquals("\"CONTENT\"", RkJson.strict.encodeToString(ReplayLevel.serializer(), ReplayLevel.CONTENT))
        assertEquals(ReplayLevel.CONTENT, RkJson.strict.decodeFromString(ReplayLevel.serializer(), "\"CONTENT\""))

        val record = ReplayExport.export(ReplayLevel.CONTENT, listOf(envelope() to toolCall()), mapOf("rc-1" to failingReceipt)).single()
        val json = RkJson.strict.encodeToString(ReplayRecord.serializer(), record)
        assertEquals(record, RkJson.strict.decodeFromString(ReplayRecord.serializer(), json))
        assertEquals("\"" + argsDigest + "\"", RkJson.encode(RkJson.parseObject(json).getValue("args_digest")))
    }
}
