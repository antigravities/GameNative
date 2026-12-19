package app.gamenative.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpClientTokensTest {
    private fun entry(token: String, at: Long) = McpTokenEntry(hashMcpToken(token), "client $at", at)

    @Test fun hashIsStableHexAndNotTheToken() {
        val h = hashMcpToken("gn_abc")
        assertEquals(h, hashMcpToken("gn_abc"))
        assertEquals(64, h.length)
        assertTrue(h.all { it in '0'..'9' || it in 'a'..'f' })
        assertFalse(h.contains("abc"))
    }

    @Test fun savedTokenMatches() {
        val entries = listOf(entry("gn_one", 1), entry("gn_two", 2))
        assertTrue(mcpTokenMatches(entries, "gn_two"))
        assertTrue(mcpTokenMatches(entries, "  gn_one "))
    }

    @Test fun unknownBlankAndMissingTokensDontMatch() {
        val entries = listOf(entry("gn_one", 1))
        assertFalse(mcpTokenMatches(entries, "gn_other"))
        assertFalse(mcpTokenMatches(entries, ""))
        assertFalse(mcpTokenMatches(entries, "   "))
        assertFalse(mcpTokenMatches(entries, null))
        assertFalse(mcpTokenMatches(emptyList(), "gn_one"))
    }

    @Test fun capDropsOldest() {
        var entries = emptyList<McpTokenEntry>()
        for (i in 1..MAX_MCP_TOKENS + 3) entries = addMcpToken(entries, entry("gn_$i", i.toLong()))
        assertEquals(MAX_MCP_TOKENS, entries.size)
        assertFalse(mcpTokenMatches(entries, "gn_1"))
        assertFalse(mcpTokenMatches(entries, "gn_3"))
        assertTrue(mcpTokenMatches(entries, "gn_4"))
        assertTrue(mcpTokenMatches(entries, "gn_${MAX_MCP_TOKENS + 3}"))
    }

    @Test fun entriesSurviveJsonRoundTrip() {
        val entries = listOf(entry("gn_one", 1), entry("gn_two", 2))
        assertEquals(entries, decodeMcpTokens(encodeMcpTokens(entries)))
        assertEquals(emptyList<McpTokenEntry>(), decodeMcpTokens(""))
        assertEquals(emptyList<McpTokenEntry>(), decodeMcpTokens("not json"))
    }

    @Test fun bearerHeaderParsing() {
        assertEquals("gn_x", McpServerService.bearerToken("Bearer gn_x"))
        assertEquals("gn_x", McpServerService.bearerToken("bearer   gn_x  "))
        assertNull(McpServerService.bearerToken("Basic abc"))
        assertNull(McpServerService.bearerToken("Bearer "))
        assertNull(McpServerService.bearerToken(null))
    }
}
