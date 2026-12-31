package com.winlator.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessHelperFindPidsTest {
    private val names = listOf("winedevice.exe", "libpulseaudio.so")

    @Test
    fun `finds a program started on its own`() {
        assertTrue(ProcessHelper.runsProgram("C:\\windows\\system32\\winedevice.exe\u0000", names))
        assertTrue(ProcessHelper.runsProgram("/data/app/lib/arm64/libpulseaudio.so\u0000--system=false\u0000", names))
    }

    @Test
    fun `finds a program started through linker64`() {
        assertTrue(ProcessHelper.runsProgram("/system/bin/linker64\u0000/data/app/lib/arm64/libpulseaudio.so\u0000--system=false\u0000", names))
    }

    @Test
    fun `ignores other programs that only mention one`() {
        assertFalse(ProcessHelper.runsProgram("A:\\Game.exe\u0000-log\u0000winedevice.exe\u0000", names))
        assertFalse(ProcessHelper.runsProgram("/system/bin/cat\u0000/data/app/lib/arm64/libpulseaudio.so\u0000", names))
        assertFalse(ProcessHelper.runsProgram("app.gamenative", names))
        assertFalse(ProcessHelper.runsProgram("", names))
        assertFalse(ProcessHelper.runsProgram("\u0000", names))
    }
}
