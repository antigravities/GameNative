package app.gamenative.powercontrol.metrics

import app.gamenative.mcp.tools.readHistory
import app.gamenative.mcp.tools.samplesCsv
import app.gamenative.powercontrol.metrics.SessionRecord.Ending
import java.io.File
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionRecordTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val start = """{"event":"start","atMs":1000,"game":"STEAM_1","bootCount":7}"""

    private fun sample(at: Long, fps: Int, cpuC: String = "60") =
        """{"timestampMs":$at,"fps":$fps.00,"cpuTempC":$cpuC,"gpuTempC":null,"cpuClustersMhz":[1958,2400],"memAvailableMb":${at / 10}}"""

    private fun log(vararg lines: String): File =
        tmp.newFile().apply { writeText(lines.joinToString("\n", postfix = "\n")) }

    @Test
    fun readsTheHeaderSummaryAndLastSamples() {
        val session = SessionRecord.read(
            log(start, sample(2000, 41469), sample(3000, 60, "71"), sample(4000, 58), """{"event":"end","atMs":4500}"""),
            keepMs = 1000,
        )

        assertEquals("STEAM_1", session.game)
        assertEquals(7, session.bootCount)
        assertEquals(4500L, session.endedMs)
        assertEquals(4000L, session.lastSampleMs)
        assertEquals(3, session.sampleCount)
        assertEquals(60.0, session.medianFps!!, 0.001)
        assertEquals(71.0, session.maxCpuTempC!!, 0.001)
        assertNull(session.maxGpuTempC)
        assertEquals(200.0, session.minMemAvailableMb!!, 0.001)
        assertEquals(2, session.samples.size)
    }

    @Test
    fun skipsWhatAPowerLossLeftBroken() {
        val file = log(start, sample(2000, 60))
        file.appendText("""{"timestampMs":3000,"fps":6""")
        file.appendBytes(ByteArray(4096))

        val session = SessionRecord.read(file, keepMs = 60_000)

        assertEquals(1, session.sampleCount)
        assertNull(session.endedMs)
    }

    @Test
    fun logsFromBeforeTheHeaderStillLoad() {
        val session = SessionRecord.read(log(sample(2000, 60)))

        assertNull(session.game)
        assertEquals(1, session.sampleCount)
        assertTrue(session.samples.isEmpty())
    }

    @Test
    fun tellsHowASessionEnded() {
        assertEquals(Ending.RUNNING, SessionRecord.ending(true, null, false, 7, 7))
        assertEquals(Ending.CLEAN, SessionRecord.ending(false, 5000, false, 7, 8))
        assertEquals(Ending.APP_DIED, SessionRecord.ending(false, null, true, 7, 8))
        assertEquals(Ending.DEVICE_RESTARTED, SessionRecord.ending(false, null, false, 7, 8))
        assertEquals(Ending.UNKNOWN, SessionRecord.ending(false, null, false, 7, 7))
        assertEquals(Ending.UNKNOWN, SessionRecord.ending(false, null, false, null, 8))
    }

    @Test
    fun matchesTheExitThatEndedTheSession() {
        assertEquals(101_000L, SessionRecord.matchingExit(100_000, listOf(50_000, 150_000, 101_000), null))
        assertNull(SessionRecord.matchingExit(100_000, listOf(50_000, 10_000_000), null))
        // The app died again after the device restarted, which says nothing about this session.
        assertNull(SessionRecord.matchingExit(100_000, listOf(200_000), bootedAtMs = 150_000))
    }

    @Test
    fun csvCountsBackFromTheLastSample() {
        val session = SessionRecord.read(log(sample(2000, 60), sample(2500, 58)), keepMs = 60_000)

        val lines = samplesCsv(session.samples).lines()

        assertTrue(lines[0].startsWith("secBeforeEnd,fps,"))
        assertTrue(lines[1].startsWith("0.5,60.00,"))
        assertTrue(lines[2].startsWith("0.0,58.00,"))
        assertTrue(lines[2].contains(",1958/2400,"))
        assertEquals(1, lines.map { line -> line.count { it == ',' } }.distinct().size)
    }

    @Test
    fun historyOfTheRunningGameIsCsvToo() {
        val file = log(start, sample(2000, 60), sample(2500, 58), sample(3000, 59))

        val history = readHistory(file.path, since = 2001, maxSamples = 1)

        assertEquals("3000", history["lastSampleMs"]!!.jsonPrimitive.content)
        assertEquals("true", history["truncated"]!!.jsonPrimitive.content)
        val lines = history["csv"]!!.jsonPrimitive.content.lines()
        assertEquals(2, lines.size)
        assertTrue(lines[1].startsWith("0.0,59.00,"))
    }

    @Test
    fun parsesMeminfo() {
        val parsed = DeviceVitals.parseMeminfo(listOf("MemTotal:        5634208 kB", "MemAvailable:    3714560 kB", "HugePages_Total:       0"))
        assertEquals(3714560L, parsed["MemAvailable"])
        assertEquals(0L, parsed["HugePages_Total"])
    }
}
