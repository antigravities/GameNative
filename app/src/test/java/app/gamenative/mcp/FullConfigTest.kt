package app.gamenative.mcp

import app.gamenative.mcp.tools.readFullConfig
import com.winlator.container.Container
import java.io.File
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FullConfigTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `settings missing from the file are added and the file's values win`() {
        val container = Container("STEAM_1").apply {
            rootDir = tmp.root
            screenSize = "960x720"
            assertTrue(saveDataChecked())
        }
        val file = File(tmp.root, ".container")
        val old = JSONObject(file.readText()).apply {
            remove("steamRelay")
            put("screenSize", "640x480")
        }
        file.writeText(old.toString())

        val config = readFullConfig(container)
        assertEquals(JsonPrimitive(false), config["steamRelay"])
        assertEquals(JsonPrimitive("640x480"), config["screenSize"])
    }
}
