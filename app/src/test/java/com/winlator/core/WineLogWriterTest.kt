package com.winlator.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WineLogWriterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun log(name: String) = File(tmp.root, name)

    private fun run(number: Int) = WineLogWriter.startCurrent(tmp.root, "=== run $number ===").also { it.append("line") }

    @Test
    fun keepsTheLastFourLogsBesidesTheCurrentOne() {
        (1..7).forEach { run(it) }

        assertEquals("=== run 7 ===\nline\n", log("wine_debug.log").readText())
        (1..4).forEach { age -> assertEquals("=== run ${7 - age} ===\nline\n", log("wine_debug.$age.log").readText()) }
        assertEquals(5, tmp.root.list()?.size)
    }

    @Test
    fun launchesWithoutOutputDontPushOutOlderLogs() {
        run(1)
        repeat(3) { WineLogWriter.startCurrent(tmp.root, "=== empty ===") }

        assertEquals(0L, log("wine_debug.log").length())
        assertEquals("=== run 1 ===\nline\n", log("wine_debug.1.log").readText())
        assertFalse(log("wine_debug.2.log").exists())
    }

    @Test
    fun deletesOldLogsOverTheLimitButNotTheNewest() {
        (1..3).forEach { run(it) }

        WineLogWriter.rotate(tmp.root, 1)

        assertTrue(log("wine_debug.1.log").readText().startsWith("=== run 3"))
        assertFalse(log("wine_debug.2.log").exists())
        assertFalse(log("wine_debug.3.log").exists())
    }

    @Test
    fun writingAfterTheLogWasClosedDoesNothing() {
        val old = run(1)
        run(2)

        old.append("late")

        assertEquals("=== run 1 ===\nline\n", log("wine_debug.1.log").readText())
    }
}
