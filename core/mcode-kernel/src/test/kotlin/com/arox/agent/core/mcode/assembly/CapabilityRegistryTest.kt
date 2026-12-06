package com.arox.agent.core.mcode.assembly

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * CapabilitySnapshot / CapabilityRegistry（Spec 01 §10.2 / ADR-30 + B1 乐观并发控制）。
 */
class CapabilityRegistryTest {

    private fun snap(version: Int, granted: Set<String>) = CapabilitySnapshot(snapshotVersion = version, capturedAt = version * 100L, granted = granted)

    @Test
    fun grantsAndMissingHonourTheImpliedCapabilities() {
        val s = snap(1, setOf("ui.tree"))
        assertTrue(s.grants(listOf("shell.self", "ui.tree", "none")))
        assertTrue(s.grants(emptyList()))
        assertFalse(s.grants(listOf("shell.privileged")))
        assertFalse(s.grants(listOf("ui.tree", "shell.root")))
        assertEquals(emptyList<String>(), s.missing(listOf("shell.self", "ui.tree", "none")))
        assertEquals(listOf("shell.privileged", "a11y.enabled"), s.missing(listOf("shell.self", "shell.privileged", "ui.tree", "a11y.enabled")))
        assertEquals(setOf("shell.self", "none"), CapabilitySnapshot.IMPLIED)
        // A snapshot without any explicit grant still holds the implied capabilities.
        val bare = CapabilitySnapshot(snapshotVersion = 1, capturedAt = 0)
        assertTrue(bare.grants(listOf("shell.self")))
        assertEquals(listOf("shell.privileged"), bare.missing(listOf("shell.self", "shell.privileged")))
    }

    @Test
    fun registryReplaceRequiresAStrictlyIncreasingVersion() {
        val reg = CapabilityRegistry(snap(1, setOf("a")))
        assertEquals(1, reg.current.snapshotVersion)
        try {
            reg.replace(snap(1, setOf("a", "b")), "same version", atStep = 1)
            fail("same version must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("snapshot_version must increase"))
        }
        try {
            reg.replace(snap(0, setOf("a")), "older version", atStep = 1)
            fail("older version must be rejected")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        assertEquals(1, reg.current.snapshotVersion)
        assertTrue(reg.eventLog().isEmpty())
        val next = snap(2, setOf("a", "b"))
        assertEquals(next, reg.replace(next, "grant b", atStep = 4))
        assertEquals(2, reg.current.snapshotVersion)
        assertEquals(1, reg.eventLog().size)
    }

    @Test
    fun replaceRecordsCapGrantWhenCapabilitiesOnlyGrow() {
        val reg = CapabilityRegistry(snap(1, setOf("a")))
        reg.replace(snap(2, setOf("a", "b")), "grant b", atStep = 4)
        reg.replace(snap(3, setOf("a", "b")), "refresh", atStep = 5)
        val log = reg.eventLog()
        assertEquals(2, log.size)
        assertEquals(CapabilityEvent(CapabilityEventKind.cap_grant, 1, 2, "grant b", 4), log[0])
        assertEquals(CapabilityEvent(CapabilityEventKind.cap_grant, 2, 3, "refresh", 5), log[1])
        // Growing from an empty snapshot is still a grant.
        val fresh = CapabilityRegistry(snap(1, emptySet()))
        fresh.replace(snap(2, setOf("a")), "first grant", atStep = 0)
        assertEquals(CapabilityEventKind.cap_grant, fresh.eventLog().single().kind)
    }

    @Test
    fun replaceRecordsCapRevokeWhenACapabilityDisappears() {
        val reg = CapabilityRegistry(snap(1, setOf("a", "b")))
        reg.replace(snap(2, setOf("a")), "b revoked", atStep = 7)
        reg.replace(snap(3, setOf("c", "a")), "swap b for c", atStep = 8)
        // 第二次 {a} → {c, a} 没有任何能力消失：记 cap_grant（只有能力消失才让在途调用失效）
        assertEquals(listOf(CapabilityEventKind.cap_revoke, CapabilityEventKind.cap_grant), reg.eventLog().map { it.kind })
        assertEquals(CapabilityEvent(CapabilityEventKind.cap_revoke, 1, 2, "b revoked", 7), reg.eventLog()[0])
        assertEquals(3, reg.current.snapshotVersion)
        assertFalse(reg.current.grants(listOf("b")))
    }

    @Test
    fun eventLogIsADefensiveCopy() {
        val reg = CapabilityRegistry(snap(1, setOf("a")))
        reg.replace(snap(2, setOf("a")), "why", atStep = 1)
        val log = reg.eventLog()
        log.toMutableList().clear()
        runCatching { (log as MutableList).clear() } // 单元素列表可能是不可变单例；无论哪种都不能影响注册表
        assertEquals(1, reg.eventLog().size)
    }

    @Test
    fun checkReturnsOkOnlyWhenTheVersionMatchesAndCapabilitiesAreGranted() {
        val reg = CapabilityRegistry(snap(3, setOf("a")))
        assertEquals(CapabilityCheck.Ok, reg.check(3, listOf("a")))
        assertEquals(CapabilityCheck.Ok, reg.check(3))
        assertEquals(CapabilityCheck.Ok, reg.check(3, listOf("a", "shell.self")))

        val stale = reg.check(2, listOf("a")) as CapabilityCheck.Lost
        assertEquals(2, stale.expected)
        assertEquals(3, stale.current)
        assertEquals(emptyList<String>(), stale.missing)
        val ahead = reg.check(4) as CapabilityCheck.Lost
        assertEquals(4, ahead.expected)
        assertEquals(3, ahead.current)

        val revoked = reg.check(3, listOf("a", "b")) as CapabilityCheck.Lost
        assertEquals(3, revoked.expected)
        assertEquals(3, revoked.current)
        assertEquals(listOf("b"), revoked.missing)

        // Once the table is swapped, every in-flight call pinned to the old version is LOST even if the capability survives.
        reg.replace(snap(4, setOf("a")), "refresh", atStep = 2)
        assertEquals(CapabilityCheck.Ok, reg.check(4, listOf("a")))
        val inFlight = reg.check(3, listOf("a")) as CapabilityCheck.Lost
        assertEquals(3, inFlight.expected)
        assertEquals(4, inFlight.current)
        assertEquals(emptyList<String>(), inFlight.missing)
    }

    @Test
    fun lostReasonCarriesBothVersionsAndTheMissingSet() {
        val lost = CapabilityCheck.Lost(expected = 2, current = 3, missing = listOf("b", "c"))
        assertEquals("capability_snapshot_version mismatch (call=2, device=3) missing=[b, c]", lost.reason)
    }

    @Test
    fun snapshotDefaultsAndEventKinds() {
        val s = CapabilitySnapshot(snapshotVersion = 1, capturedAt = 5)
        assertFalse(s.shizuku.binderAlive)
        assertEquals(null, s.shizuku.uid)
        assertEquals(RootCapability(), s.root)
        assertEquals(RomInfo(), s.rom)
        assertFalse(s.a11yEnabled)
        assertFalse(s.screenshotCapable)
        assertFalse(s.notificationListener)
        assertFalse(s.overlayGranted)
        assertTrue(s.safGrants.isEmpty())
        assertEquals(Channel.sideload, s.channel)
        assertEquals(0, s.slotGeneration)
        assertTrue(s.granted.isEmpty())
        assertEquals(listOf("cap_grant", "cap_revoke", "cap_binder_dead", "cap_perception_channel_changed", "cap_executor_dead"), CapabilityEventKind.entries.map { it.name })
        assertEquals(listOf("play", "sideload", "enterprise"), Channel.entries.map { it.name })
        assertEquals(listOf("builtin", "mcp", "skill", "plugin", "bundle"), DescriptorSource.entries.map { it.name })
    }
}
