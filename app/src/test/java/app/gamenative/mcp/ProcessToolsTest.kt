package app.gamenative.mcp

import app.gamenative.mcp.tools.CpuTicks
import app.gamenative.mcp.tools.cpuShare
import org.junit.Assert.assertEquals
import org.junit.Test

class ProcessToolsTest {
    @Test fun percentOfOneCoreFromTheDifference() {
        val share = cpuShare(CpuTicks(1000, 500), CpuTicks(1240, 530), intervalSec = 3.0, ticksPerSec = 100)
        assertEquals(80.0, share.user, 0.001)
        assertEquals(10.0, share.kernel, 0.001)
        assertEquals(90.0, share.total, 0.001)
    }

    @Test fun severalBusyThreadsGoOverOneCore() {
        assertEquals(250.0, cpuShare(CpuTicks(0, 0), CpuTicks(500, 0), 2.0, 100).total, 0.001)
    }

    @Test fun startedDuringTheIntervalCountsFromZero() {
        assertEquals(50.0, cpuShare(null, CpuTicks(80, 20), 2.0, 100).total, 0.001)
    }

    @Test fun reusedIdCountsFromZero() {
        assertEquals(10.0, cpuShare(CpuTicks(9000, 9000), CpuTicks(20, 0), 2.0, 100).total, 0.001)
    }

    @Test fun noIntervalIsZero() {
        assertEquals(0.0, cpuShare(CpuTicks(0, 0), CpuTicks(100, 0), 0.0, 100).total, 0.001)
    }
}
