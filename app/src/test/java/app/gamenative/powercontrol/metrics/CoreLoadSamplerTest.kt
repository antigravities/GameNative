package app.gamenative.powercontrol.metrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreLoadSamplerTest {
    // /proc/stat per-core lines: user nice system idle iowait ...
    private fun line(cpu: Int, busy: Long, idle: Long) = "cpu$cpu $busy 0 0 $idle 0 0 0"

    @Test
    fun firstSampleHasNoLoads() {
        val sampler = CoreLoadSampler()
        assertNull(sampler.sample(listOf(line(0, 100, 100), line(1, 100, 100))))
        assertTrue(sampler.lastPerCore.isEmpty())
    }

    @Test
    fun perCoreLoadsMatchDeltasAndMaxIsTheBusiestCore() {
        val sampler = CoreLoadSampler()
        sampler.sample(listOf(line(0, 100, 100), line(1, 100, 100), line(2, 100, 100)))
        // core0: +100 busy / +0 idle = 100%; core1: +10 busy / +90 idle = 10%; core2: +50 / +50 = 50%
        val max = sampler.sample(listOf(line(0, 200, 100), line(1, 110, 190), line(2, 150, 150)))
        assertEquals(100, max)
        assertEquals(listOf(100, 10, 50), sampler.lastPerCore)
    }

    @Test
    fun offlineCoreIsNull() {
        val sampler = CoreLoadSampler()
        sampler.sample(listOf(line(0, 100, 100), line(2, 100, 100)))
        sampler.sample(listOf(line(0, 150, 150), line(2, 175, 125)))
        assertEquals(listOf(50, null, 75), sampler.lastPerCore)
    }

    @Test
    fun resetClearsPerCore() {
        val sampler = CoreLoadSampler()
        sampler.sample(listOf(line(0, 100, 100)))
        sampler.sample(listOf(line(0, 150, 150)))
        sampler.reset()
        assertTrue(sampler.lastPerCore.isEmpty())
    }
}
