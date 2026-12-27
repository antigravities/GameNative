package app.gamenative.mcp

import app.gamenative.mcp.tools.ToolArgumentException
import app.gamenative.mcp.tools.launchConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LaunchConfigTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private val saved = json("""{"screenSize":"960x720","emulator":"FEXCore","showFPS":false,"startupSelection":1,"wineVersion":"proton"}""")

    @Test fun keepsOnlyWhatDiffers() {
        assertEquals(json("""{"emulator":"Box64"}"""), launchConfig(json("""{"emulator":"Box64","screenSize":"960x720"}"""), saved))
    }

    @Test fun convertsToTheTypeOfTheSavedValue() {
        assertEquals(json("""{"showFPS":true,"startupSelection":2}"""), launchConfig(json("""{"showFPS":"true","startupSelection":"2"}"""), saved))
    }

    @Test fun configStringsMayBeMissingFromTheSavedConfig() {
        assertEquals(json("""{"dxwrapperConfig":"version=2.4"}"""), launchConfig(json("""{"dxwrapperConfig":"version=2.4"}"""), saved))
    }

    @Test fun rejectsOtherKeysAndTypes() {
        listOf("""{"wineVersion":"other"}""", """{"extraData":{}}""", """{"audioDriver":"alsa"}""", """{"showFPS":"maybe"}""").forEach {
            assertThrows(ToolArgumentException::class.java) { launchConfig(json(it), saved) }
        }
    }
}
