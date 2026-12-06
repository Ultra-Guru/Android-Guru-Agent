package com.arox.agent.core.mcode.model

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.contract.ModelLayout
import com.arox.agent.core.mcode.contract.ModelRequest
import com.arox.agent.core.mcode.contract.ModelCallRecord
import com.arox.agent.core.mcode.contract.ParamsFingerprint
import com.arox.agent.core.mcode.contract.Purpose
import com.arox.agent.core.mcode.contract.ResponseContract
import com.arox.agent.core.mcode.contract.RunUsage
import com.arox.agent.core.mcode.contract.StrictSchema
import com.arox.agent.core.mcode.stream.AdapterProfile
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** ModelCallRecord 簿与 ProviderCapabilities 档案（卷02 A2-17 / ADR-33）。 */
class ModelSupportTest {

    private fun request(layout: ModelLayout = layout("asm-9"), toolsHash: String = "sha256:tools") = ModelRequest(
        callId = "mc-1",
        runId = "run-1",
        step = 3,
        purpose = Purpose.PRIMARY,
        provider = "fake",
        modelActualId = "model-x",
        layout = layout,
        paramsFingerprint = ParamsFingerprint(toolsHash = toolsHash),
        responseContract = ResponseContract(strictSchema = StrictSchema.OFF, streaming = true),
    )

    private fun layout(assemblyRef: String) = ModelLayout(
        assemblyRef = assemblyRef,
        planEpoch = 17,
        groundSnapshotRef = "gs-1",
        planDeltaSchemaRef = "rk://schema/plan_delta@1",
    )

    private fun record(fingerprint: String, id: String) = ModelCallRecord(
        recordId = id, callId = id, runId = "run-1", step = 1, purpose = Purpose.PRIMARY, provider = "fake",
        requestFingerprint = fingerprint, responseRawRef = "blob://$id", thinkingSignaturePresent = false,
        runUsage = RunUsage.NOT_PROVIDED, latencyMs = 5,
    )

    @Test
    fun `request fingerprint is deterministic and covers layout and tools`() {
        val a = ModelCallRecorder.fingerprint(request())
        val b = ModelCallRecorder.fingerprint(request())
        assertEquals(a, b)
        assertNotEquals(a, ModelCallRecorder.fingerprint(request(layout = layout("asm-10"))))
        assertNotEquals(a, ModelCallRecorder.fingerprint(request(toolsHash = "sha256:other")))
        assertEquals("sha256:", a.take(7))
        assertEquals(71, a.length)
    }

    @Test
    fun `recorder keeps one record per call and finds by fingerprint`() {
        val recorder = ModelCallRecorder()
        val fp = ModelCallRecorder.fingerprint(request())
        recorder.record(record(fp, "mcr-1"))
        recorder.record(record("sha256:other", "mcr-2"))
        assertEquals(2, recorder.count)
        assertEquals("mcr-1", recorder.findByFingerprint(fp)?.recordId)
        assertNull(recorder.findByFingerprint("sha256:missing"))
        assertEquals(2, recorder.countByPurpose(Purpose.PRIMARY))
        assertEquals(0, recorder.countByPurpose(Purpose.REPAIR))
    }

    @Test
    fun `duplicate fingerprint keeps the first record (replay never re-asks)`() {
        val recorder = ModelCallRecorder()
        val fp = "sha256:dup"
        recorder.record(record(fp, "first"))
        recorder.record(record(fp, "second"))
        assertEquals("first", recorder.findByFingerprint(fp)?.recordId)
        assertEquals(2, recorder.all().size)
    }

    @Test
    fun `provider profiles expire by ttl and negotiate once`() {
        val now = arrayOf(1_000L)
        val capabilities = ProviderCapabilities(RkConstants.DEFAULT)
        val key = ProviderKey("fake", "model-x", "v1")
        assertNull(capabilities.get(key, now[0]))
        var negotiations = 0
        val profile = capabilities.getOrNegotiate(key, now[0]) {
            negotiations += 1
            ProviderCapabilities.defaultProfile(key, now[0], ttlMs = 10_000, adapter = AdapterProfile.openAiLike())
        }
        assertEquals(1, negotiations)
        assertNotNull(capabilities.get(key, now[0] + 9_999))
        now[0] += 10_001
        assertNull("expired profile must not be served", capabilities.get(key, now[0]))
        capabilities.getOrNegotiate(key, now[0]) { negotiations += 1; ProviderCapabilities.defaultProfile(key, now[0], ttlMs = 10_000) }
        assertEquals(2, negotiations)
        assertEquals(1, capabilities.size())
    }

    @Test
    fun `probe interactions are bounded by P-08`() {
        val capabilities = ProviderCapabilities(RkConstants.DEFAULT)
        val key = ProviderKey("fake", "model-x", "v1")
        val tooMany = ProviderCapabilities.defaultProfile(key, 0L, 1_000L).copy(probeInteractions = RkConstants.DEFAULT.probeMaxInteractions + 1)
        assertThrows(IllegalArgumentException::class.java) { capabilities.put(tooMany) }
        val atLimit = ProviderCapabilities.defaultProfile(key, 0L, 1_000L).copy(probeInteractions = RkConstants.DEFAULT.probeMaxInteractions)
        capabilities.put(atLimit)
        assertNotNull(capabilities.get(key, 0L))
    }

    @Test
    fun `fingerprint is independent of call id and step (same inputs replay to the same cache entry)`() {
        val first = request().copy(callId = "mc-a", step = 1, purpose = Purpose.PRIMARY)
        val second = request().copy(callId = "mc-b", step = 9, purpose = Purpose.REPAIR)
        assertEquals(ModelCallRecorder.fingerprint(first), ModelCallRecorder.fingerprint(second))
        assertNotEquals(
            ModelCallRecorder.fingerprint(request()),
            ModelCallRecorder.fingerprint(request().copy(modelActualId = JsonPrimitive("model-y").content)),
        )
    }
}
