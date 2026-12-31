package app.gamenative.steamrelay

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.gamenative.steamrelay.SteamRelayDlls.Action
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SteamRelayDllsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val steam get() = folder.root
    private val marker get() = File(steam, ".gamenative_steam_relay")
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `nothing to do while it's off and was never on`() {
        assertEquals(Action.NONE, SteamRelayDlls.actionFor(false, steam))
    }

    @Test
    fun `installs both dlls once`() {
        File(steam, "steamclient64.dll").writeText("the normal one")
        assertEquals(Action.INSTALL, SteamRelayDlls.actionFor(true, steam))
        assertTrue(SteamRelayDlls.install(context, steam))
        for (name in listOf("steamclient.dll", "steamclient64.dll")) {
            assertTrue(name, File(steam, name).length() > 10_000_000L)
        }
        assertEquals(Action.NONE, SteamRelayDlls.actionFor(true, steam))
    }

    @Test
    fun `a new build or an unfinished install is installed again`() {
        marker.writeText("steam_relay/older.txz")
        assertEquals(Action.INSTALL, SteamRelayDlls.actionFor(true, steam))
        marker.writeText("installing")
        assertEquals(Action.INSTALL, SteamRelayDlls.actionFor(true, steam))
    }

    @Test
    fun `turning it off brings the normal dlls back`() {
        marker.writeText(SteamRelayDlls.ARCHIVE)
        assertEquals(Action.RESTORE, SteamRelayDlls.actionFor(false, steam))
        SteamRelayDlls.onRestored(steam)
        assertEquals(Action.NONE, SteamRelayDlls.actionFor(false, steam))
    }
}
