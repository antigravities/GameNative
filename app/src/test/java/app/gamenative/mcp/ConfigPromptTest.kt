package app.gamenative.mcp

import app.gamenative.mcp.tools.PartChange
import app.gamenative.mcp.tools.ToolArgumentException
import app.gamenative.mcp.tools.changedParts
import app.gamenative.mcp.tools.configPromptLines
import app.gamenative.mcp.tools.launchChanges
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ConfigPromptTest {
    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private val saved = json(
        """{"screenSize":"1280x960","fexcorePreset":"EXTREME","graphicsDriver":"Wrapper","graphicsDriverConfig":"version=A,syncFrame=0",
            "dxwrapper":"dxvk","dxwrapperConfig":"version=3.2.1,async=1,asyncCache=1","envVars":"WINEESYNC=1 TU_DEBUG=noconform",
            "execArgs":"","showFPS":false}""",
    )

    @Test fun findsThePartsThatDiffer() {
        assertEquals(
            listOf(PartChange("version", "1", "2"), PartChange("b", "3", null), PartChange("c", null, "4")),
            changedParts("dxwrapperConfig", "version=1,a=1,b=3", "version=2,a=1,c=4"),
        )
        assertEquals(
            listOf(PartChange("A", "1", "x y")),
            changedParts("envVars", "A=1 B=2", "A=x\\ y B=2"),
        )
    }

    @Test fun fallsBackToWholeValues() {
        assertNull(changedParts("screenSize", "a=1", "a=2"))
        // Nothing may change without showing up: another order, repeated names and stray text.
        assertNull(changedParts("dxwrapperConfig", "a=1,b=2", "b=2,a=1"))
        assertNull(changedParts("dxwrapperConfig", "a=1", "a=1,a=2"))
        assertNull(changedParts("dxwrapperConfig", "a=1", "a=1,b"))
    }

    @Test fun promptShowsOnlyNewValues() {
        val changes = json(
            """{"screenSize":"800x600","fexcorePreset":"INTERMEDIATE","graphicsDriver":"wrapper-v2",
                "graphicsDriverConfig":"version=B,syncFrame=0,adrenotoolsTurnip=1","dxwrapperConfig":"version=async-1.10.3,async=1,asyncCache=0",
                "envVars":"WINEESYNC=1 TU_DEBUG=noconform PULSE_LATENCY_MSEC=40","execArgs":"/SKIP"}""",
        )
        assertEquals(
            listOf(
                "800x600, FEX preset INTERMEDIATE",
                "driver: wrapper-v2, B, adrenotoolsTurnip=1",
                "dxvk: async-1.10.3, asyncCache=0",
                "env: PULSE_LATENCY_MSEC=40",
                "exec args: /SKIP",
            ),
            configPromptLines(saved, changes),
        )
    }

    @Test fun promptKeepsOneSettingOnOneLine() {
        assertEquals(listOf("exec args: a\uFFFDdriver: b"), configPromptLines(saved, json("""{"execArgs":"a\ndriver: b"}""")))
        assertEquals(listOf("showFPS true"), configPromptLines(saved, json("""{"showFPS":true}""")))
        assertEquals(listOf("dxwrapper: wined3d"), configPromptLines(saved, json("""{"dxwrapper":"wined3d"}""")))
    }

    @Test fun launchChangesAreWhatIsNotSavedYet() {
        val config = json("""{"screenSize":"800x600","fexcorePreset":"EXTREME","showFPS":true}""")
        val env = mapOf("WINEESYNC" to "1", "PULSE_LATENCY_MSEC" to "40", "DXVK_HUD" to "fps")
        assertEquals(
            json("""{"screenSize":"800x600","envVars":"WINEESYNC=1 TU_DEBUG=noconform PULSE_LATENCY_MSEC=40","execArgs":"/SKIP"}"""),
            launchChanges(saved, config, env, "/SKIP", setOf("showFPS", "DXVK_HUD")),
        )
        assertEquals(JsonObject(emptyMap()), launchChanges(saved, JsonObject(emptyMap()), mapOf("WINEESYNC" to "1"), null, emptySet()))
        assertThrows(ToolArgumentException::class.java) { launchChanges(saved, config, env, null, setOf("DXVK_HUDD")) }
    }
}
