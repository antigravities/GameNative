package app.gamenative.mcp

import app.gamenative.mcp.tools.RegistryKey
import app.gamenative.mcp.tools.ToolArgumentException
import app.gamenative.mcp.tools.parseRegistryKey
import app.gamenative.mcp.tools.registryData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RegistryToolsTest {
    @Test fun keysAcceptShortAndLongHiveNames() {
        assertEquals(RegistryKey("HKCU", "Software\\Wine"), parseRegistryKey("HKCU\\Software\\Wine"))
        assertEquals(RegistryKey("HKLM", "Software"), parseRegistryKey("hkey_local_machine\\Software\\"))
        assertEquals(RegistryKey("HKCU", ""), parseRegistryKey("HKCU"))
    }

    @Test fun badKeysAreRejected() {
        listOf("", "Software\\Wine", "HKCR\\.txt", "HKCU\\Software\\\\Wine").forEach { key ->
            assertThrows(ToolArgumentException::class.java) { parseRegistryKey(key) }
        }
    }

    @Test fun numbersBecomeHex() {
        assertEquals("64", registryData("dword", "100"))
        assertEquals("64", registryData("dword", "0x64"))
        assertEquals("ffffffff", registryData("dword", "-1"))
        assertEquals("ffffffffffffffff", registryData("qword", "18446744073709551615"))
    }

    @Test fun binaryAcceptsSeparators() {
        assertEquals("01ff00", registryData("binary", "01 ff,00"))
        assertEquals("", registryData("binary", ""))
    }

    @Test fun badValuesAreRejected() {
        listOf(
            "dword" to "4294967296",
            "dword" to "1.5",
            "dword" to "abc",
            "binary" to "0",
            "binary" to "zz",
            "string" to "a\u0000b",
            "multi_string" to "a",
        ).forEach { (type, value) ->
            assertThrows(ToolArgumentException::class.java) { registryData(type, value) }
        }
    }
}
