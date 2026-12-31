package app.gamenative.launch

import app.gamenative.data.GameSource
import com.winlator.container.Container
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SteamRelayGateTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun container(steamRelay: Boolean = true) = Container("STEAM_1").apply {
        rootDir = tmp.root
        isSteamRelay = steamRelay
        isSteamOfflineMode = false
        isLaunchRealSteam = false
        isLaunchBionicSteam = false
        isUseLegacyDRM = false
    }

    private fun reloaded() = Container("STEAM_1").apply {
        rootDir = tmp.root
        loadData(JSONObject(File(tmp.root, ".container").readText()))
    }

    @Test
    fun `only launches with the Steam emulator use the relay`() {
        assertTrue(SteamRelayGate.usesRelay(container(), GameSource.STEAM))
        assertFalse(SteamRelayGate.usesRelay(container(steamRelay = false), GameSource.STEAM))
        assertFalse(SteamRelayGate.usesRelay(container(), GameSource.EPIC))
        assertFalse(SteamRelayGate.usesRelay(container().apply { isSteamOfflineMode = true }, GameSource.STEAM))
        assertFalse(SteamRelayGate.usesRelay(container().apply { isLaunchRealSteam = true }, GameSource.STEAM))
        assertFalse(SteamRelayGate.usesRelay(container().apply { isUseLegacyDRM = true }, GameSource.STEAM))
    }

    @Test
    fun `the answer is kept until the relay is turned off`() {
        container().apply {
            assertFalse(isSteamRelayAccepted)
            setSteamRelayAccepted()
            assertTrue(saveDataChecked())
        }
        assertTrue(reloaded().isSteamRelayAccepted)

        reloaded().apply {
            isSteamRelay = false
            assertTrue(saveDataChecked())
        }
        reloaded().apply {
            isSteamRelay = true
            assertTrue(saveDataChecked())
        }
        assertFalse(reloaded().isSteamRelayAccepted)
    }
}
