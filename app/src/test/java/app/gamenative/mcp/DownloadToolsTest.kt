package app.gamenative.mcp

import app.gamenative.mcp.tools.ToolArgumentException
import app.gamenative.mcp.tools.downloadState
import app.gamenative.mcp.tools.parseSteamAppId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DownloadToolsTest {
    @Test fun acceptsPrefixedAndBareIds() {
        assertEquals(236450, parseSteamAppId("STEAM_236450"))
        assertEquals(236450, parseSteamAppId(" 236450 "))
    }

    @Test fun rejectsOtherStoresAndJunk() {
        listOf("GOG_123", "STEAM_", "STEAM_0", "-5", "STEAM_12a", "../1", "99999999999").forEach {
            assertThrows(it, ToolArgumentException::class.java) { parseSteamAppId(it) }
        }
    }

    @Test fun runningDownloadWinsOverDiskState() {
        assertEquals("downloading", downloadState(active = true, finishing = false, installed = true, resumable = true))
        // The complete marker is written before the cloud save sync, so it's already "installed" here.
        assertEquals("finishing", downloadState(active = true, finishing = true, installed = true, resumable = false))
    }

    @Test fun idleStates() {
        assertEquals("installed", downloadState(active = false, finishing = false, installed = true, resumable = false))
        assertEquals("paused", downloadState(active = false, finishing = false, installed = false, resumable = true))
        assertEquals("not_installed", downloadState(active = false, finishing = false, installed = false, resumable = false))
    }
}
