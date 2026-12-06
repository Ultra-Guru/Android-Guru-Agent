package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.ConnectedServicesProvider
import com.arox.agent.core.engine.EnvironmentInfoProvider
import com.arox.agent.core.engine.PrivilegeInfoProvider
import com.arox.agent.core.engine.kernel.KernelHostFixtures.assembly
import com.arox.agent.core.mcode.grounding.Freshness
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineGroundingPortTest {

    @Test
    fun `snapshot carries the assembly ref and a blob-backed summary the gateway can resolve`() = runTest {
        var now = 5_000L
        val scope = KernelRunScope()
        val port = EngineGroundingPort(
            scope = scope,
            ids = { prefix -> "$prefix-1" },
            clock = { now },
            environment = object : EnvironmentInfoProvider {
                override fun environmentSummary(): String = "ubuntu=ready keyboard=on"
            },
            privilege = object : PrivilegeInfoProvider {
                override fun currentLevel(): String = "ROOT"
            },
            connected = object : ConnectedServicesProvider {
                override fun connectedServicesSummary(): String = "mcp: fs(2 tools)"
            },
        )

        val snapshot = port.captureSnapshot("run-9", assembly("read_file", "write_file"))

        assertEquals("ground-1", snapshot.snapshotId)
        assertEquals("run-9", snapshot.runId)
        assertEquals("asm-t", snapshot.assemblyRef)
        assertEquals(Freshness.fresh, snapshot.freshness(now))
        assertEquals("blob://ground-ground-1", snapshot.capabilitySummaryRef)
        val summary = scope.blob.get(snapshot.capabilitySummaryRef!!)!!.decodeToString()
        assertTrue(summary.contains("privilege=ROOT"))
        assertTrue(summary.contains("assembled=2 tool(s)"))
        assertTrue(summary.contains("ubuntu=ready keyboard=on"))
        assertTrue(summary.contains("mcp: fs(2 tools)"))
        assertEquals(summary, scope.groundSummary(snapshot.snapshotId))
        assertEquals(snapshot, scope.ground)
    }

    @Test
    fun `without providers the summary says telemetry is none instead of inventing state`() = runTest {
        val scope = KernelRunScope()
        val snapshot = EngineGroundingPort(scope, { p -> "$p-2" }, { 0L }).captureSnapshot("run-1", assembly("read_file"))
        val summary = scope.groundSummary(snapshot.snapshotId)
        assertNotNull(summary)
        assertTrue(summary!!.contains("privilege=unknown"))
        assertTrue(summary.contains("telemetry=none"))
        assertTrue(summary.contains("assembled=1 tool(s)"))
        assertEquals(null, scope.groundSummary("none"))
    }
}
