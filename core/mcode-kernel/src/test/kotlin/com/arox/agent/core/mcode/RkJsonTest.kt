package com.arox.agent.core.mcode

import com.arox.agent.core.mcode.contract.PlanDelta
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * RkJson 契约测试：规范形（Python `json.dumps(sort_keys=True, separators=(",",":"))` 同语义）、
 * SHA-256 向量、strict（additionalProperties:false）与 lenient 的分界。
 */
class RkJsonTest {

    // ── canonical ─────────────────────────────────────────────────────────────

    @Test
    fun canonicalSortsKeysRecursivelyIncludingInsideArrays() {
        val obj = buildJsonObject {
            put("b", 1)
            put("a", buildJsonObject { put("d", 2); put("c", 3) })
            put("Z", buildJsonArray { add(buildJsonObject { put("y", 1); put("x", 2) }) })
        }
        // String natural order (code points): uppercase sorts before lowercase, exactly like Python sort_keys.
        assertEquals("""{"Z":[{"x":2,"y":1}],"a":{"c":3,"d":2},"b":1}""", RkJson.canonical(obj))
    }

    @Test
    fun canonicalMatchesPythonJsonDumpsWithSortedKeysAndCompactSeparators() {
        // python: json.dumps(obj, sort_keys=True, separators=(",", ":")) with
        // obj = {"z": [1, 1.0, "b", None, True], "a": {"y": False, "x": "s"}, "m": {}, "esc": "q\"b\\n\n\t", "e": []}
        val obj = buildJsonObject {
            put("z", buildJsonArray { add(1); add(1.0); add("b"); add(JsonNull); add(true) })
            put("a", buildJsonObject { put("y", false); put("x", "s") })
            put("m", buildJsonObject { })
            put("esc", "q\"b\\n\n\t")
            put("e", buildJsonArray { })
        }
        val expected = """{"a":{"x":"s","y":false},"e":[],"esc":"q\"b\\n\n\t","m":{},"z":[1,1.0,"b",null,true]}"""
        assertEquals(expected, RkJson.canonical(obj))
        assertEquals(expected, RkJson.canonical(RkJson.parseObject(expected)))
    }

    @Test
    fun canonicalKeepsNumberLiteralsVerbatim() {
        // 1.0 must not be rewritten to 1; exponent / trailing zero / negative zero / big ints stay as written.
        val parsed = RkJson.parseObject("""{"x":1.0,"y":1e3,"z":-0.5,"big":12345678901234567890123,"t":0.10,"neg":-0,"i":42}""")
        assertEquals(
            """{"big":12345678901234567890123,"i":42,"neg":-0,"t":0.10,"x":1.0,"y":1e3,"z":-0.5}""",
            RkJson.canonical(parsed),
        )
        val built = buildJsonObject { put("x", 1.0); put("i", 1); put("l", 1L); put("f", 2.5f) }
        assertEquals("""{"f":2.5,"i":1,"l":1,"x":1.0}""", RkJson.canonical(built))
        assertNotEquals(RkJson.canonical(buildJsonObject { put("x", 1.0) }), RkJson.canonical(buildJsonObject { put("x", 1) }))
    }

    @Test
    fun canonicalEscapesStringsAndKeys() {
        val obj = buildJsonObject {
            put("quote\"back\\slash\n\t\u0001", "line1\nline2\ttab \"q\" \\ \u001f /")
        }
        assertEquals(
            """{"quote\"back\\slash\n\t\u0001":"line1\nline2\ttab \"q\" \\ \u001f /"}""",
            RkJson.canonical(obj),
        )
        // Control characters below 0x20 are escaped; the slash is not; escaping is applied to keys as well as values.
        assertTrue(RkJson.canonical(buildJsonObject { put("k", "\u0000") }).contains("\\u0000"))
    }

    @Test
    fun canonicalRendersJsonNullAsNullAndStringNullQuoted() {
        val obj = buildJsonObject { put("a", JsonNull); put("b", JsonPrimitive("null")); put("c", true); put("d", false) }
        assertEquals("""{"a":null,"b":"null","c":true,"d":false}""", RkJson.canonical(obj))
    }

    @Test
    fun canonicalPreservesArrayOrderAndHandlesEveryTopLevelShape() {
        val arr = buildJsonArray {
            add(JsonNull)
            add(buildJsonArray { add(3); add(1); add(2) })
            add("s")
            add(JsonObject(emptyMap()))
        }
        assertEquals("""[null,[3,1,2],"s",{}]""", RkJson.canonical(arr))
        assertEquals("{}", RkJson.canonical(JsonObject(emptyMap())))
        assertEquals("7", RkJson.canonical(JsonPrimitive(7)))
        assertEquals("\"s\"", RkJson.canonical(JsonPrimitive("s")))
        assertEquals("null", RkJson.canonical(JsonNull))
    }

    @Test
    fun canonicalIsIndependentOfKeyInsertionOrderAndHashRefUsesIt() {
        val a = buildJsonObject { put("b", 2); put("a", buildJsonObject { put("y", 1); put("x", 1) }) }
        val b = buildJsonObject { put("a", buildJsonObject { put("x", 1); put("y", 1) }); put("b", 2) }
        assertEquals(RkJson.canonical(a), RkJson.canonical(b))
        assertEquals("""{"a":{"x":1,"y":1},"b":2}""", RkJson.canonical(a))
        assertEquals(RkJson.hashRef("""{"a":{"x":1,"y":1},"b":2}"""), RkJson.hashRef(a))
        assertEquals(RkJson.hashRef(a), RkJson.hashRef(b))
    }

    // ── sha256Hex / hashRef ───────────────────────────────────────────────────

    @Test
    fun sha256HexMatchesWellKnownVectors() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", RkJson.sha256Hex("abc"))
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", RkJson.sha256Hex(""))
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", RkJson.sha256Hex("hello"))
        assertEquals(
            "d7a8fbb307d7809469ca9abcb0082e4f8d5651e46d3cdb762d02d0bf37c9e592",
            RkJson.sha256Hex("The quick brown fox jumps over the lazy dog"),
        )
    }

    @Test
    fun sha256HexEncodesTextAsUtf8AndPadsLeadingZeroBytes() {
        // The "abc" digest contains the bytes 0x01, 0x03 and 0x00: every one of them must be two hex digits wide.
        assertEquals(64, RkJson.sha256Hex("abc").length)
        val text = "h\u00e9llo \u4f60\u597d"
        assertEquals(RkJson.sha256Hex(text.toByteArray(Charsets.UTF_8)), RkJson.sha256Hex(text))
        assertNotEquals(RkJson.sha256Hex(text.toByteArray(Charsets.UTF_16)), RkJson.sha256Hex(text))
        assertEquals(RkJson.sha256Hex(byteArrayOf()), RkJson.sha256Hex(""))
    }

    @Test
    fun hashRefPrefixesTheSha256Hex() {
        assertEquals("sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", RkJson.hashRef("abc"))
        assertEquals("sha256:" + RkJson.sha256Hex("abc"), RkJson.hashRef("abc"))
        assertEquals("sha256:" + RkJson.sha256Hex("{}"), RkJson.hashRef(JsonObject(emptyMap())))
        assertTrue(RkJson.hashRef("anything").matches(Regex("sha256:[0-9a-f]{64}")))
    }

    // ── strict vs lenient ─────────────────────────────────────────────────────

    private val planDeltaJson =
        """{"plan_delta_id":"pd-1","run_id":"run-1","step":1,"plan_epoch":3,"assembly_id":"asm-1",""" +
            """"ground_snapshot_ref":"rk://ground/1","intent":"open settings",""" +
            """"candidate_actions":[{"tool_id":"mcode.local.device.read","args":{},"consent_required":false}]}"""

    private fun withExtraKey(json: String, extra: String): String = json.dropLast(1) + "," + extra + "}"

    @Test
    fun strictDecodesAValidPlanDeltaAndEncodesEveryContractKey() {
        val delta = RkJson.strict.decodeFromString(PlanDelta.serializer(), planDeltaJson)
        assertEquals("pd-1", delta.planDeltaId)
        assertEquals("run-1", delta.runId)
        assertEquals(1, delta.step)
        assertEquals(3, delta.planEpoch)
        assertEquals("open settings", delta.intent)
        assertEquals(1, delta.candidateActions.size)
        assertEquals("mcode.local.device.read", delta.candidateActions[0].toolId)

        val encoded = RkJson.strict.encodeToString(PlanDelta.serializer(), delta)
        // encodeDefaults + explicitNulls: defaults and nullable keys are always written; no tier-like keys appear.
        assertTrue(encoded.contains("\"target\":null"))
        assertTrue(encoded.contains("\"subgoals\":[]"))
        assertTrue(encoded.contains("\"incremental_note\":null"))
        assertTrue(encoded.contains("\"procedure_ref\":null"))
        assertTrue(encoded.contains("\"consent_required\":false"))
        assertFalse(encoded.contains("\"mode\""))
        assertFalse(encoded.contains("\"tier\""))
        assertFalse(encoded.contains("\n"))
        assertEquals(delta, RkJson.strict.decodeFromString(PlanDelta.serializer(), encoded))
    }

    @Test
    fun strictRejectsUnknownKeysBecauseContractsAreAdditionalPropertiesFalse() {
        val poisoned = withExtraKey(planDeltaJson, """"mode":"deep"""")
        try {
            RkJson.strict.decodeFromString(PlanDelta.serializer(), poisoned)
            fail("strict must reject an unknown key (INV-01 guard against tier fields)")
        } catch (e: SerializationException) {
            assertTrue(e.message!!.contains("mode"))
        }
    }

    @Test
    fun lenientAcceptsUnknownKeysButStillBindsKnownOnes() {
        val poisoned = withExtraKey(planDeltaJson, """"mode":"deep","tier":"x"""")
        val delta = RkJson.lenient.decodeFromString(PlanDelta.serializer(), poisoned)
        assertEquals("pd-1", delta.planDeltaId)
        assertEquals(3, delta.planEpoch)
        assertEquals(1, delta.candidateActions.size)
        assertEquals("mcode.local.device.read", delta.candidateActions[0].toolId)
        assertEquals(0, delta.candidateActions[0].args.size)
    }

    @Test
    fun strictAndLenientBothRejectAMissingRequiredField() {
        val missing = planDeltaJson.replace(
            ""","candidate_actions":[{"tool_id":"mcode.local.device.read","args":{},"consent_required":false}]""",
            "",
        )
        for (json in listOf(RkJson.strict, RkJson.lenient)) {
            try {
                json.decodeFromString(PlanDelta.serializer(), missing)
                fail("${if (json === RkJson.strict) "strict" else "lenient"} must reject a missing candidate_actions")
            } catch (e: SerializationException) {
                assertTrue(e.message!!.contains("candidate_actions"))
            }
        }
    }

    @Test
    fun strictRejectsAFieldWithTheWrongJsonType() {
        val wrongType = planDeltaJson.replace("\"step\":1", "\"step\":\"not-a-number\"")
        try {
            RkJson.strict.decodeFromString(PlanDelta.serializer(), wrongType)
            fail("strict must reject a non-numeric value for an Int field")
        } catch (e: SerializationException) {
            // expected
        }
        val wrongShape = planDeltaJson.replace("\"candidate_actions\":[", "\"candidate_actions\":{")
        try {
            RkJson.strict.decodeFromString(PlanDelta.serializer(), wrongShape)
            fail("strict must reject an object where an array is declared")
        } catch (e: SerializationException) {
            // expected
        }
    }

    @Test
    fun jsonInstanceBehaviourIsConfiguredAsDocumented() {
        // strict: unknown keys rejected (additionalProperties:false), defaults + explicit nulls always written, compact.
        val encoded = RkJson.strict.encodeToString(PlanDelta.serializer(), RkJson.strict.decodeFromString(PlanDelta.serializer(), planDeltaJson))
        assertTrue(encoded.contains("\"target\":null"))
        assertTrue(encoded.contains("\"consent_required\":false"))
        assertFalse(encoded.contains('\n'))
        // lenient: unknown keys tolerated on read; still writes defaults.
        val lenient = RkJson.lenient.decodeFromString(PlanDelta.serializer(), withExtraKey(planDeltaJson, "\"mode\":\"deep\""))
        val lenientEncoded = RkJson.lenient.encodeToString(PlanDelta.serializer(), lenient)
        assertTrue(lenientEncoded.contains("\"consent_required\":false"))
        assertFalse(lenientEncoded.contains("\"mode\""))
    }

    @Test
    fun parseObjectParseArrayAndEncodeEnforceTopLevelShape() {
        assertEquals(buildJsonObject { put("a", 1) }, RkJson.parseObject("""{"a":1}"""))
        assertEquals(buildJsonArray { add(1); add(2) }, RkJson.parseArray("""[1,2]"""))
        try {
            RkJson.parseObject("[1]")
            fail("parseObject must reject an array")
        } catch (e: IllegalArgumentException) {
            // expected: shape error, not a decoding error
        }
        try {
            RkJson.parseArray("""{"a":1}""")
            fail("parseArray must reject an object")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        assertEquals("""{"b":1,"a":2}""", RkJson.encode(buildJsonObject { put("b", 1); put("a", 2) }))
        assertEquals("null", RkJson.encode(JsonNull))
    }

    @Test
    fun parseObjectRejectsMalformedJsonWithASerializationException() {
        try {
            RkJson.parseObject("""{"a":""")
            fail("malformed JSON must be rejected")
        } catch (e: SerializationException) {
            // expected
        }
    }

    @Test
    fun contractVersionConstantsArePinned() {
        assertEquals("RK-Spec 1.2.1", RkJson.KERNEL_CONTRACT_VERSION)
        assertEquals("mcc@1", RkJson.MODEL_CONTRACT_VERSION)
        assertEquals("rk://schema/plan_delta@1", RkJson.PLAN_DELTA_SCHEMA_REF)
        assertEquals(com.arox.agent.core.mcode.contract.ModelRequest.CONTRACT_VERSION, RkJson.MODEL_CONTRACT_VERSION)
    }
}
