package app.gamenative.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AllowAllWindowTest {
    private var clock = 1_000L
    private val window = AllowAllWindow { clock }

    @Test fun closedUntilStarted() {
        assertNull(window.current())
        assertEquals(0L, window.remainingMs())
    }

    @Test fun closesByItselfAfterTheDuration() {
        window.start()
        assertEquals(AllowAllWindow.DURATION_MS, window.remainingMs())
        clock += AllowAllWindow.DURATION_MS - 1
        assertNotNull(window.current())
        clock += 1
        // Nobody called end(): the clock alone has to close it.
        assertNull(window.current())
        assertEquals(0L, window.remainingMs())
    }

    @Test fun endClosesItEarly() {
        window.start()
        window.end()
        assertNull(window.current())
        assertNull(window.until.value)
    }

    @Test fun laterWindowIsADifferentOne() {
        window.start()
        val first = window.current()
        window.end()
        clock += 5
        window.start()
        assertNotEquals(first, window.current())
    }
}
