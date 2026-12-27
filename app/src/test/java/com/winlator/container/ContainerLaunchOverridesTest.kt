package com.winlator.container

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ContainerLaunchOverridesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun savedJson() = JSONObject(File(tmp.root, ".container").readText())

    private fun launchContainer(overrides: String): Container {
        Container("STEAM_1").apply {
            rootDir = tmp.root
            screenSize = "960x720"
            dxWrapperConfig = ""
            assertTrue(saveDataChecked())
        }
        return Container("STEAM_1").apply {
            rootDir = tmp.root
            loadDataForLaunch(savedJson(), JSONObject(overrides))
        }
    }

    @Test
    fun usesTheOverridesButSavesTheOldValues() {
        val container = launchContainer("""{"screenSize":"640x480","dxwrapperConfig":"version=2.4"}""")
        assertEquals("640x480", container.screenSize)
        assertEquals("version=2.4", container.dxWrapperConfig)

        container.dxWrapperConfig = "version=2.4,async=1"
        container.putExtra("played", "yes")
        assertTrue(container.saveDataChecked())

        assertEquals("960x720", savedJson().getString("screenSize"))
        assertFalse(savedJson().has("dxwrapperConfig"))
        assertEquals("yes", savedJson().getJSONObject("extraData").getString("played"))
    }

    @Test
    fun savesWhatTheUserEdited() {
        val container = launchContainer("""{"screenSize":"640x480","dxwrapperConfig":"version=2.4"}""")

        container.screenSize = "1280x960"
        container.keepEditedLaunchOverrides()
        assertTrue(container.saveDataChecked())

        assertEquals("1280x960", savedJson().getString("screenSize"))
        assertFalse(savedJson().has("dxwrapperConfig"))
    }

    @Test
    fun aNormalLoadEndsTheOverrides() {
        val container = launchContainer("""{"screenSize":"640x480"}""")

        container.loadData(savedJson().put("screenSize", "800x600"))
        assertTrue(container.saveDataChecked())

        assertEquals("800x600", savedJson().getString("screenSize"))
    }
}
