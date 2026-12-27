package app.gamenative.gamefixes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.winlator.container.Container
import com.winlator.core.WineRegistryEditor
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UserRegistryDefaultsFixTest {
    private lateinit var context: Context
    private lateinit var tempDir: File
    private lateinit var container: Container
    private val key = "Software\\Acclaim\\Re-Volt\\1.0"
    private val userReg get() = File(tempDir, ".wine/user.reg")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = Files.createTempDirectory("user_registry_defaults_fix_test_").toFile()
        container = mockk(relaxed = true)
        every { container.rootDir } returns tempDir
        every { container.envVars } returns ""
        every { container.screenSize } returns "960x720"
        userReg.parentFile?.mkdirs()
        userReg.writeText("WINE REGISTRY Version 2\n\n[Software\\\\Wine] 1700000000\n\"Version\"=\"win10\"\n")
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun apply() = assertTrue(STEAM_Fix_287310.apply(context, "287310", tempDir.absolutePath, "A:\\", container))

    private fun value(name: String): Int? = WineRegistryEditor(userReg).use { it.getDwordValue(key, name) }

    @Test
    fun firstLaunch_getsControllerAndResolution() {
        apply()
        assertEquals(0, value("Joystick"))
        assertEquals(0x02000000, value("KeyLeft"))
        assertEquals(0x01000005, value("KeyFire"))
        assertEquals(960, value("ScreenWidth"))
        assertEquals(720, value("ScreenHeight"))
        assertEquals(1, value("Texture24"))
        assertEquals("win10", WineRegistryEditor(userReg).use { it.getStringValue("Software\\Wine", "Version") })
    }

    @Test
    fun wideContainer_keepsTheGamesResolution() {
        every { container.screenSize } returns "1280x720"
        apply()
        assertEquals(0, value("Joystick"))
        assertNull(value("ScreenWidth"))
    }

    @Test
    fun savedSettings_areLeftAlone() {
        WineRegistryEditor(userReg).use {
            it.setCreateKeyIfNotExist(true)
            it.setStringValue(key, "PlayerName", "Player")
            it.setDwordValue(key, "Joystick", -1)
        }
        val before = userReg.readText()
        apply()
        assertEquals(before, userReg.readText())
    }
}
