package com.winlator.container

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ContainerConfigBackupTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun savedContainer(): File {
        val root = tmp.newFolder("xuser-STEAM_1")
        val container = Container("STEAM_1").apply {
            rootDir = root
            screenSize = "960x720"
        }
        assertTrue(container.saveDataChecked())
        return root
    }

    @Test
    fun zeroedConfig_loadsFromBackupAndRepairsTheConfig() {
        val root = savedContainer()
        val config = File(root, ".container")
        val good = config.readText()
        config.writeBytes(ByteArray(good.length))

        val loaded = ContainerManager.loadContainer("STEAM_1", root)

        assertEquals("960x720", loaded?.screenSize)
        assertEquals(good, config.readText())
    }

    @Test
    fun missingConfig_loadsFromBackupWithoutWritingTheConfig() {
        val root = savedContainer()
        val config = File(root, ".container")
        assertTrue(config.delete())

        assertNotNull(ContainerManager.loadContainer("STEAM_1", root))
        assertFalse(config.exists())
    }

    @Test
    fun configAndBackupBroken_doesNotLoad() {
        val root = savedContainer()
        File(root, ".container").writeText("")
        File(root, ".container.bak").writeText("{\"screenSize\":")

        assertNull(ContainerManager.loadContainer("STEAM_1", root))
    }

    @Test
    fun setAside_keepsTheFilesAndPicksAFreeName() {
        val home = tmp.root
        repeat(2) { i ->
            val root = File(home, "xuser-STEAM_1").apply { mkdirs() }
            File(root, "save.dat").writeText("save $i")
            assertTrue(ContainerManager.setAsideBrokenContainer(root))
            assertFalse(root.exists())
        }

        assertEquals("save 0", File(home, "xuser-STEAM_1(broken)/save.dat").readText())
        assertEquals("save 1", File(home, "xuser-STEAM_1(broken 2)/save.dat").readText())
    }
}
