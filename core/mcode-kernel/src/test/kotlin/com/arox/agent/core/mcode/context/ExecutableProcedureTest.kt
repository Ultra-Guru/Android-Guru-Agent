package com.arox.agent.core.mcode.context

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.assembly.DescriptorOrigin
import com.arox.agent.core.mcode.assembly.ToolDescriptor
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ExecutableProcedure / ProcedureLibrary 契约锁（卷04 §7 + A4-2 / A4-3）：
 * contains_code 恒 false、准入门槛、依赖交集式增量失效、stale→invalid 只在重校验失败、模板展开。
 */
class ExecutableProcedureTest {

    private val library = ProcedureLibrary()
    private val resolveTool = "mcode.local.device.resolve_semantic_target"
    private val toggleTool = "mcode.local.device.toggle"
    private val otherTool = "mcode.local.other"

    private val bindings = ProcedureBindings(
        capabilitySnapshotVersion = 17,
        slotGeneration = 42,
        protocolVersion = 3,
        aciVersion = "2.1",
        definitionHash = "sha256:toggle@1.2.0",
    )

    private val template = listOf(
        ActionTemplate(tool = resolveTool, argsFrom = "functional_key"),
        ActionTemplate(tool = toggleTool, args = JsonObject(mapOf("value" to JsonPrimitive(false))), refFrom = "step_0.ref"),
    )

    private fun descriptor(id: String) = ToolDescriptor(
        id = id,
        namespace = "mcode.local.device",
        source = DescriptorOrigin.builtin("device", "1.2.0"),
        capability = "device.actuate",
        inputSchema = JsonObject(emptyMap()),
        definitionHash = RkJson.hashRef(id),
    )

    private fun assembly(
        snapshot: Int = 17,
        slot: Int = 42,
        protocol: Int = 3,
        selected: List<String> = listOf(resolveTool, toggleTool),
        channel: Channel = Channel.sideload,
    ) = AssemblyPlan(
        assemblyId = "asm-1",
        selected = selected,
        capabilitySnapshotVersion = snapshot,
        channel = channel,
        slotGeneration = slot,
        protocolVersion = protocol,
        planEpoch = 1,
        descriptors = listOf(resolveTool, toggleTool, otherTool).associateWith { descriptor(it) },
    )

    private fun procedure(
        status: ProcedureStatus = ProcedureStatus.valid,
        verified: Int = 3,
        provenance: List<String> = listOf("run-8a11", "run-8c02", "run-9f2c"),
        payload: PayloadType = PayloadType.steps,
        actionTemplate: List<ActionTemplate> = template,
        bindings: ProcedureBindings = this.bindings,
        procedureId: String = "proc-settings-notification-off@3",
        version: Int = 3,
        intentKey: String = "turn_off_notifications",
    ) = ExecutableProcedure(
        procedureId = procedureId,
        version = version,
        functionalKey = "settings.notification.disable",
        intentKey = intentKey,
        preconditions = listOf("ui.screen == Settings/Notification", "cap.a11y.enabled == true"),
        actionTemplate = actionTemplate,
        checkpoints = listOf(ProcedureCheckpoint(after = 1, assertion = "ui_tree_hash changed")),
        verifiedCount = verified,
        provenance = provenance,
        dependencyDeclaration = DependencyDeclaration(
            requiredCapabilities = listOf("a11y.enabled"),
            toolDescriptorVersion = "mcode.local.device.toggle@1.2.0",
            inputSchemaHash = "sha256:input",
            channelMask = listOf(Channel.sideload, Channel.enterprise),
        ),
        status = status,
        bindings = bindings,
        containsCode = false,
        payloadType = payload,
    )

    private fun revalidate(
        procedure: ExecutableProcedure,
        changedTools: Set<String> = emptySet(),
        changedCaps: Set<String> = emptySet(),
        snapshot: Int = 17,
        slot: Int = 42,
        protocol: Int = 3,
    ) = library.revalidate(procedure, assembly(snapshot, slot, protocol), changedTools, changedCaps, snapshot, slot, protocol)

    // ── 结构不变量（A4-3）────────────────────────────────────────────────────────

    @Test
    fun `ExecutableProcedure 构造即拒绝 contains_code=true`() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            procedure().copy(containsCode = true)
        }
        assertTrue(e.message!!.contains("INV-03"))
    }

    @Test
    fun `依赖集合 = 模板 tool id 并 required_capabilities`() {
        val p = procedure()
        assertEquals(setOf(resolveTool, toggleTool), p.dependencyToolIds())
        assertEquals(setOf("a11y.enabled"), p.dependencyCapabilities())
        assertEquals(3, p.distinctRunCount())
        assertTrue(p.isAdmissible(minVerified = 3, minDistinctRuns = 2))
        assertFalse(p.copy(provenance = listOf("run-1", "run-1")).isAdmissible(minVerified = 3, minDistinctRuns = 2))
    }

    // ── 准入（M-08 / M-09）──────────────────────────────────────────────────────

    @Test
    fun `register 准入满足 verified 与跨 run 阈值的程序`() {
        assertTrue(library.register(procedure()))
        assertNull(library.lastRejection)
        assertEquals(1, library.all().size)
        assertEquals("proc-settings-notification-off@3", library.byFunctionalKey("settings.notification.disable")?.procedureId)
        assertEquals("proc-settings-notification-off@3", library.byId("proc-settings-notification-off@3")?.procedureId)
        assertNull(library.byFunctionalKey("missing"))
        assertEquals(3, RkConstants.DEFAULT.procedureMinVerified)
        assertEquals(2, RkConstants.DEFAULT.procedureMinDistinctRuns)
    }

    @Test
    fun `register 拒绝 verified_count 不足并写 lastRejection`() {
        assertFalse(library.register(procedure(verified = 2)))
        assertTrue(library.lastRejection!!.contains("verified_count"))
        assertTrue(library.all().isEmpty())
        assertTrue(library.register(procedure(verified = 3)))
        assertNull(library.lastRejection)
    }

    @Test
    fun `register 拒绝单 run provenance`() {
        assertFalse(library.register(procedure(provenance = listOf("run-8a11", "run-8a11", "run-8a11", ""))))
        assertTrue(library.lastRejection!!.contains("distinct"))
        assertTrue(library.register(procedure(provenance = listOf("run-8a11", "run-8c02"))))
    }

    @Test
    fun `register 拒绝 invalid 状态与空 action_template`() {
        assertFalse(library.register(procedure(status = ProcedureStatus.invalid)))
        assertTrue(library.lastRejection!!.contains("invalid"))
        assertFalse(library.register(procedure(payload = PayloadType.data_ref, actionTemplate = emptyList())))
        assertTrue(library.lastRejection!!.contains("action_template"))
        assertTrue(library.register(procedure(status = ProcedureStatus.stale)))
    }

    @Test
    fun `register 同 procedure_id 高版本覆盖、低版本被拒`() {
        assertTrue(library.register(procedure(version = 3)))
        assertFalse(library.register(procedure(version = 2)))
        assertTrue(library.lastRejection!!.contains("older version"))
        assertTrue(library.register(procedure(version = 4)))
        assertEquals(1, library.all().size)
        assertEquals(4, library.all().single().version)
    }

    @Test
    fun `byFunctionalKey 优先 valid 再取高版本`() {
        assertTrue(library.register(procedure(procedureId = "proc-a@1", version = 1)))
        assertTrue(library.register(procedure(procedureId = "proc-b@2", version = 2)))
        assertEquals("proc-b@2", library.byFunctionalKey("settings.notification.disable")?.procedureId)
        val stale = revalidate(library.byId("proc-b@2")!!, snapshot = 18)
        assertEquals(ProcedureStatus.stale, stale.status)
        library.confirmStale(stale, revalidationPassed = false)
        assertEquals("proc-a@1", library.byFunctionalKey("settings.notification.disable")?.procedureId)
        assertEquals("proc-a@1", library.byKey("settings.notification.disable", "turn_off_notifications")?.procedureId)
        assertNotNull(library.remove("proc-a@1"))
        assertNull(library.remove("proc-a@1"))
        assertEquals("proc-b@2", library.byFunctionalKey("settings.notification.disable")?.procedureId)
        assertEquals(ProcedureStatus.invalid, library.byFunctionalKey("settings.notification.disable")?.status)
    }

    // ── 增量失效（S-15 / S-22 / A4-2）───────────────────────────────────────────

    @Test
    fun `revalidate 快照未变且变更集合与依赖无交集时保持 valid`() {
        assertTrue(library.register(procedure()))
        val r = revalidate(library.all().single(), changedTools = setOf(otherTool), changedCaps = setOf("shell.root"))
        assertEquals(ProcedureStatus.valid, r.status)
        assertEquals(ProcedureStatus.valid, library.all().single().status)
    }

    @Test
    fun `revalidate 模板工具变更时置 stale 并同步库内`() {
        assertTrue(library.register(procedure()))
        val r = revalidate(library.all().single(), changedTools = setOf(otherTool, toggleTool))
        assertEquals(ProcedureStatus.stale, r.status)
        assertEquals(ProcedureStatus.stale, library.all().single().status)
        assertEquals(17, r.bindings.capabilitySnapshotVersion)
    }

    @Test
    fun `revalidate required_capability 变更时置 stale`() {
        assertTrue(library.register(procedure()))
        assertEquals(ProcedureStatus.stale, revalidate(library.all().single(), changedCaps = setOf("a11y.enabled")).status)
    }

    @Test
    fun `revalidate 快照版本或槽位或协议变化时置 stale`() {
        assertTrue(library.register(procedure()))
        assertEquals(ProcedureStatus.stale, revalidate(procedure(), snapshot = 18).status)
        assertEquals(ProcedureStatus.stale, revalidate(procedure(), slot = 43).status)
        assertEquals(ProcedureStatus.stale, revalidate(procedure(), protocol = 4).status)
        assertEquals(ProcedureStatus.valid, revalidate(procedure()).status)
    }

    @Test
    fun `revalidate stale 程序在依赖无交集时回到 valid 并对齐绑定`() {
        val stale = procedure(status = ProcedureStatus.stale)
        val r = revalidate(stale, snapshot = 18, slot = 43, protocol = 4)
        assertEquals(ProcedureStatus.valid, r.status)
        assertEquals(18, r.bindings.capabilitySnapshotVersion)
        assertEquals(43, r.bindings.slotGeneration)
        assertEquals(4, r.bindings.protocolVersion)
        assertEquals("2.1", r.bindings.aciVersion)
        assertEquals("sha256:toggle@1.2.0", r.bindings.definitionHash)
    }

    @Test
    fun `revalidate stale 程序在依赖有交集时保持 stale`() {
        val r = revalidate(procedure(status = ProcedureStatus.stale), changedTools = setOf(resolveTool), snapshot = 18)
        assertEquals(ProcedureStatus.stale, r.status)
        assertEquals(17, r.bindings.capabilitySnapshotVersion)
    }

    @Test
    fun `revalidate invalid 程序原样返回`() {
        val invalid = procedure(status = ProcedureStatus.invalid)
        assertEquals(invalid, revalidate(invalid, changedTools = setOf(toggleTool), snapshot = 99))
        assertTrue(library.all().isEmpty())
    }

    @Test
    fun `非严格模式下任何变更都把程序置 stale`() {
        val lenient = ProcedureLibrary(RkConstants(procedureSnapshotStrict = false))
        assertTrue(lenient.register(procedure()))
        val r = lenientRevalidate(lenient, lenient.all().single())
        assertEquals(ProcedureStatus.stale, r.status)
        assertEquals(ProcedureStatus.valid, lenient.revalidate(procedure(), assembly(), emptySet(), emptySet(), 17, 42, 3).status)
    }

    private fun lenientRevalidate(lib: ProcedureLibrary, p: ExecutableProcedure) =
        lib.revalidate(p, assembly(), setOf(otherTool), emptySet(), 17, 42, 3)

    @Test
    fun `confirmStale 重校验失败才转 invalid 通过回到 valid 且 valid 原样返回`() {
        assertTrue(library.register(procedure()))
        val stale = revalidate(library.all().single(), snapshot = 18)
        assertEquals(ProcedureStatus.stale, stale.status)
        val revived = library.confirmStale(stale, revalidationPassed = true)
        assertEquals(ProcedureStatus.valid, revived.status)
        assertEquals(ProcedureStatus.valid, library.all().single().status)
        val againStale = revalidate(revived, snapshot = 18)
        val dead = library.confirmStale(againStale, revalidationPassed = false)
        assertEquals(ProcedureStatus.invalid, dead.status)
        assertEquals(ProcedureStatus.invalid, library.all().single().status)
        assertEquals(1, library.all().size)
        val valid = procedure()
        assertEquals(valid, library.confirmStale(valid, revalidationPassed = false))
    }

    @Test
    fun `isExpandableIn 要求 valid 且工具仍在 selected 且渠道命中`() {
        val p = procedure()
        assertTrue(library.isExpandableIn(p, assembly()))
        assertFalse(library.isExpandableIn(p, assembly(selected = listOf(resolveTool))))
        assertFalse(library.isExpandableIn(p, assembly(channel = Channel.play)))
        assertFalse(library.isExpandableIn(p.copy(status = ProcedureStatus.stale), assembly()))
    }

    // ── 展开（S2）───────────────────────────────────────────────────────────────

    @Test
    fun `expand 把 args_from functional_key 写入 args 的 key 并保持不可解析的 ref_from 模板`() {
        val actions = library.expand(procedure())
        assertEquals(2, actions.size)
        assertEquals(resolveTool, actions[0].toolId)
        assertEquals("settings.notification.disable", actions[0].args["key"]!!.jsonPrimitive.content)
        assertFalse(actions[0].args.containsKey("value"))
        assertEquals(toggleTool, actions[1].toolId)
        assertEquals(JsonObject(mapOf("value" to JsonPrimitive(false))), actions[1].args)
        assertFalse(actions[1].consentRequired)
    }

    @Test
    fun `expand 用 bindings 解析 ref_from 与自定义 args_from`() {
        val p = procedure(
            actionTemplate = listOf(
                ActionTemplate(tool = resolveTool, argsFrom = "account"),
                ActionTemplate(tool = toggleTool, args = JsonObject(mapOf("value" to JsonPrimitive(false))), refFrom = "step_0.ref"),
            ),
        )
        val actions = library.expand(p, bindings = mapOf("account" to JsonPrimitive("receipts/2026-12"), "step_0.ref" to JsonPrimitive("node-42")))
        assertEquals("receipts/2026-12", actions[0].args["account"]!!.jsonPrimitive.content)
        assertFalse(actions[0].args.containsKey("key"))
        assertEquals(false, actions[1].args["value"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("node-42", actions[1].args["ref"]!!.jsonPrimitive.content)
        val unresolved = library.expand(p)
        assertEquals(JsonObject(emptyMap()), unresolved[0].args)
    }

    @Test
    fun `expand 对非 valid 程序返回空表`() {
        assertTrue(library.expand(procedure(status = ProcedureStatus.stale)).isEmpty())
        assertTrue(library.expand(procedure(status = ProcedureStatus.invalid)).isEmpty())
    }

    // ── 序列化纪律 ──────────────────────────────────────────────────────────────

    @Test
    fun `序列化使用 snake_case 且 strict 解码拒绝未知键与 contains_code=true`() {
        val p = procedure()
        val json = RkJson.strict.encodeToString(ExecutableProcedure.serializer(), p)
        for (key in listOf("\"procedure_id\"", "\"functional_key\"", "\"intent_key\"", "\"action_template\"", "\"verified_count\"", "\"dependency_declaration\"", "\"channel_mask\"", "\"contains_code\":false", "\"payload_type\":\"steps\"", "\"capability_snapshot_version\":17", "\"args_from\":\"functional_key\"", "\"ref_from\":\"step_0.ref\"")) {
            assertTrue("missing $key in $json", json.contains(key))
        }
        assertEquals(p, RkJson.strict.decodeFromString(ExecutableProcedure.serializer(), json))
        assertThrows(SerializationException::class.java) {
            RkJson.strict.decodeFromString(ExecutableProcedure.serializer(), json.replaceFirst("{", "{\"extra\":1,"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RkJson.strict.decodeFromString(ExecutableProcedure.serializer(), json.replace("\"contains_code\":false", "\"contains_code\":true"))
        }
    }
}
