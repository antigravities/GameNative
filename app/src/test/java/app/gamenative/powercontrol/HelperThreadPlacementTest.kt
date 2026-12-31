package app.gamenative.powercontrol

import app.gamenative.powercontrol.PowerManager.CoreCluster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HelperThreadPlacementTest {
    private fun clusters(vararg sizeAndCapacity: Pair<Int, Long>): List<CoreCluster> {
        var next = 0
        return sizeAndCapacity.map { (size, capacity) -> CoreCluster("c", List(size) { next++ }, capacity) }
    }

    @Test
    fun `6+2 keeps helpers off the two fast cores`() {
        assertEquals((0..5).toList(), HelperThreadPlacement.helperCores(clusters(0 to 0L, 6 to 400L, 2 to 1024L)))
    }

    @Test
    fun `3+4+1 keeps helpers off the prime core`() {
        assertEquals((0..6).toList(), HelperThreadPlacement.helperCores(clusters(3 to 325L, 4 to 825L, 1 to 1024L)))
    }

    @Test
    fun `4+4 is left alone`() {
        assertEquals(emptyList<Int>(), HelperThreadPlacement.helperCores(clusters(4 to 400L, 4 to 1024L)))
    }

    @Test
    fun `unknown capacities or equal cores are left alone`() {
        assertEquals(emptyList<Int>(), HelperThreadPlacement.helperCores(clusters(6 to 0L, 2 to 0L)))
        assertEquals(emptyList<Int>(), HelperThreadPlacement.helperCores(clusters(2 to 1024L, 2 to 1024L)))
        assertEquals(emptyList<Int>(), HelperThreadPlacement.helperCores(emptyList()))
    }

    @Test
    fun `helper processes are found by their command line`() {
        val names = listOf("winedevice.exe", "libpulseaudio.so")
        assertTrue(HelperThreadPlacement.isProcess("C:\\windows\\system32\\winedevice.exe\u0000", names))
        assertTrue(HelperThreadPlacement.isProcess("/system/bin/linker64\u0000/data/app/lib/arm64/libpulseaudio.so\u0000--system=false\u0000", names))
        assertFalse(HelperThreadPlacement.isProcess("A:\\Game.exe\u0000-log\u0000winedevice.exe\u0000", names))
        assertFalse(HelperThreadPlacement.isProcess("", names))
    }
}
