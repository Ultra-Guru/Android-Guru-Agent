package com.arox.agent.core.mcode.hooks

import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.hooks.HookContext
import com.arox.agent.core.mcode.hooks.HookDecision
import com.arox.agent.core.mcode.hooks.HookHandler
import com.arox.agent.core.mcode.hooks.KernelHook
import com.arox.agent.core.mcode.hooks.KernelHooks
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 编译期枚举钩子（卷03 A3-7，P-14）：六个固定触发点、静态注册、只观测与校验；
 * Block 只能出现在 PRE_DISPATCH / PRE_VERDICT 两个合法场景。
 */
class KernelHooksTest {

    private fun ctx(
        hook: KernelHook,
        ran: List<String> = emptyList(),
        required: List<String> = emptyList(),
        step: Int = 3,
    ) = HookContext(hook = hook, step = step, validatorsRan = ran, validatorSetRequired = required)

    @Test
    fun fireProceedsWhenNoHandlerIsRegistered() = runTest {
        val hooks = KernelHooks()
        for (hook in KernelHook.entries) {
            assertEquals(0, hooks.handlerCount(hook))
            assertTrue(hooks.isEnabled(hook))
            assertEquals(HookDecision.Proceed, hooks.fire(ctx(hook)))
        }
    }

    @Test
    fun blockShortCircuitsTheRemainingHandlers() = runTest {
        val calls = mutableListOf<String>()
        val hooks = KernelHooks()
            .register(KernelHook.PRE_DISPATCH, HookHandler { c -> calls += "first"; HookDecision.Block("ASSEMBLY_STALE", "detail for ${c.step}") })
            .register(KernelHook.PRE_DISPATCH, HookHandler { calls += "second"; HookDecision.Proceed })
        val decision = hooks.fire(ctx(KernelHook.PRE_DISPATCH)) as HookDecision.Block
        assertEquals("ASSEMBLY_STALE", decision.causeCode)
        assertEquals("detail for 3", decision.detail)
        assertEquals(listOf("first"), calls)
    }

    @Test
    fun theFirstBlockingReasonWins() = runTest {
        val hooks = KernelHooks()
            .register(KernelHook.PRE_VERDICT, HookHandler { HookDecision.Block("FIRST") })
            .register(KernelHook.PRE_VERDICT, HookHandler { HookDecision.Block("SECOND", "later") })
        val decision = hooks.fire(ctx(KernelHook.PRE_VERDICT)) as HookDecision.Block
        assertEquals("FIRST", decision.causeCode)
        assertNull(decision.detail)
    }

    @Test
    fun handlersRunInRegistrationOrderAndProceedChainsToTheNext() = runTest {
        val calls = mutableListOf<String>()
        val hooks = KernelHooks()
            .register(KernelHook.POST_RESULT, HookHandler { calls += "a"; HookDecision.Proceed })
            .register(KernelHook.POST_RESULT, HookHandler { calls += "b"; HookDecision.Proceed })
            .register(KernelHook.POST_RESULT, HookHandler { calls += "c"; HookDecision.Proceed })
        assertEquals(HookDecision.Proceed, hooks.fire(ctx(KernelHook.POST_RESULT)))
        assertEquals(listOf("a", "b", "c"), calls)
        assertEquals(3, hooks.handlerCount(KernelHook.POST_RESULT))
        assertEquals(0, hooks.handlerCount(KernelHook.PRE_EMIT))
    }

    @Test
    fun aDisabledHookProceedsWithoutRunningItsHandlers() = runTest {
        val calls = mutableListOf<String>()
        val hooks = KernelHooks()
            .register(KernelHook.PRE_DISPATCH, HookHandler { calls += "blocked"; HookDecision.Block("X") })
            .setEnabled(KernelHook.PRE_DISPATCH, false)
        assertFalse(hooks.isEnabled(KernelHook.PRE_DISPATCH))
        assertEquals(HookDecision.Proceed, hooks.fire(ctx(KernelHook.PRE_DISPATCH)))
        assertTrue(calls.isEmpty())
        hooks.setEnabled(KernelHook.PRE_DISPATCH, true)
        assertEquals("X", (hooks.fire(ctx(KernelHook.PRE_DISPATCH)) as HookDecision.Block).causeCode)
        assertEquals(listOf("blocked"), calls)
    }

    @Test
    fun disablingOneHookDoesNotAffectTheOthers() = runTest {
        val hooks = KernelHooks()
            .register(KernelHook.PRE_DISPATCH, HookHandler { HookDecision.Block("A") })
            .register(KernelHook.PRE_VERDICT, HookHandler { HookDecision.Block("B") })
            .setEnabled(KernelHook.PRE_DISPATCH, false)
        assertEquals(HookDecision.Proceed, hooks.fire(ctx(KernelHook.PRE_DISPATCH)))
        assertEquals("B", (hooks.fire(ctx(KernelHook.PRE_VERDICT)) as HookDecision.Block).causeCode)
        assertTrue(hooks.isEnabled(KernelHook.PRE_VERDICT))
    }

    @Test
    fun handlersOnlyReceiveTheirOwnHook() = runTest {
        val seen = mutableListOf<KernelHook>()
        val hooks = KernelHooks().register(KernelHook.PRE_COMPACT, HookHandler { seen += it.hook; HookDecision.Proceed })
        hooks.fire(ctx(KernelHook.PRE_COMPACT))
        hooks.fire(ctx(KernelHook.PRE_EMIT))
        assertEquals(listOf(KernelHook.PRE_COMPACT), seen)
    }

    @Test
    fun theContextSnapshotReachesTheHandlerUnchanged() = runTest {
        val assembly = com.arox.agent.core.mcode.assembly.AssemblyPlan(
            assemblyId = "asm-1",
            selected = emptyList(),
            capabilitySnapshotVersion = 1,
            channel = com.arox.agent.core.mcode.assembly.Channel.sideload,
            slotGeneration = 0,
            protocolVersion = 1,
            planEpoch = 1,
        )
        val observation = com.arox.agent.core.mcode.contract.Observation.success("r-1", durationMs = 12)
        val context = HookContext(
            hook = KernelHook.ON_FAILURE,
            step = 9,
            assembly = assembly,
            observation = observation,
            validatorsRan = listOf("validate.aci"),
            validatorSetRequired = listOf("validate.aci"),
        )
        var received: HookContext? = null
        val hooks = KernelHooks().register(KernelHook.ON_FAILURE, HookHandler { c -> received = c; HookDecision.Proceed })
        hooks.fire(context)
        assertSame(context, received)
        assertEquals("asm-1", received!!.assembly!!.assemblyId)
        assertSame(observation, received!!.observation)
        assertEquals(9, received!!.step)
    }

    @Test
    fun defaultsBlockPreVerdictWhileTheValidatorSetIsIncomplete() = runTest {
        val hooks = KernelHooks.defaults()
        assertEquals(1, hooks.handlerCount(KernelHook.PRE_VERDICT))
        for (hook in KernelHook.entries.filter { it != KernelHook.PRE_VERDICT }) assertEquals(0, hooks.handlerCount(hook))

        val blocked = hooks.fire(ctx(KernelHook.PRE_VERDICT, ran = listOf("validate.aci"), required = listOf("validate.aci", "validate.goal"))) as HookDecision.Block
        assertEquals("VALIDATOR_SET_INCOMPLETE", blocked.causeCode)
        assertEquals("validators not run: [validate.goal]", blocked.detail)

        val several = hooks.fire(ctx(KernelHook.PRE_VERDICT, required = listOf("validate.a", "validate.b"))) as HookDecision.Block
        assertEquals("validators not run: [validate.a, validate.b]", several.detail)

        // All ran (order does not matter), nothing required, or extra validators: proceed.
        assertEquals(HookDecision.Proceed, hooks.fire(ctx(KernelHook.PRE_VERDICT, ran = listOf("validate.goal", "validate.aci"), required = listOf("validate.aci", "validate.goal"))))
        assertEquals(HookDecision.Proceed, hooks.fire(ctx(KernelHook.PRE_VERDICT)))
        assertEquals(HookDecision.Proceed, hooks.fire(ctx(KernelHook.PRE_VERDICT, ran = listOf("validate.aci", "validate.extra"), required = listOf("validate.aci"))))
        // The built-in rule does not touch other trigger points.
        assertEquals(HookDecision.Proceed, hooks.fire(ctx(KernelHook.PRE_DISPATCH, required = listOf("validate.goal"))))
    }

    @Test
    fun registerReturnsTheSameInstanceForChaining() {
        val hooks = KernelHooks()
        assertSame(hooks, hooks.register(KernelHook.PRE_EMIT, HookHandler { HookDecision.Proceed }))
        assertEquals(1, hooks.handlerCount(KernelHook.PRE_EMIT))
    }

    @Test
    fun hookEnumHasTheSixFixedTriggerPointsInOrder() {
        assertEquals(
            listOf("PRE_DISPATCH", "POST_RESULT", "ON_FAILURE", "PRE_EMIT", "PRE_COMPACT", "PRE_VERDICT"),
            KernelHook.entries.map { it.name },
        )
    }

    @Test
    fun hookContextDefaultsAreEmptyAndReadOnly() {
        val ctx = HookContext(hook = KernelHook.PRE_DISPATCH, step = 0)
        assertNull(ctx.assembly)
        assertTrue(ctx.actions.isEmpty())
        assertNull(ctx.observation)
        assertNull(ctx.belief)
        assertNull(ctx.plan)
        assertTrue(ctx.validatorsRan.isEmpty())
        assertTrue(ctx.validatorSetRequired.isEmpty())
    }
}
