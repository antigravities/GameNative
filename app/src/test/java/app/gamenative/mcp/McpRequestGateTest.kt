package app.gamenative.mcp

import app.gamenative.mcp.McpRequestGate.Decision
import io.ktor.http.HttpMethod
import org.junit.Assert.assertEquals
import org.junit.Test

class McpRequestGateTest {
    private fun decide(path: String, method: HttpMethod = HttpMethod.Get) = McpRequestGate.decide(path, method)

    @Test
    fun canonicalSessionOpeningRequestsPrompt() {
        assertEquals(Decision.PROMPT, decide("/ws"))
        assertEquals(Decision.PROMPT, decide("/sse"))
        // any method on /ws prompts rather than guessing which ones could upgrade
        assertEquals(Decision.PROMPT, decide("/ws", HttpMethod.Post))
    }

    @Test
    fun ssePostsToExistingSessionsPass() {
        assertEquals(Decision.PASS, decide("/sse", HttpMethod.Post))
        assertEquals(Decision.PASS, decide("/sse", HttpMethod.Delete))
    }

    /** Spellings the router may resolve to /ws or /sse; the first two were real bypasses. */
    @Test
    fun nonCanonicalSpellingsAreRejected() {
        listOf(
            "//ws", "/%77s", "/%77%73", "/%2Fws", "/ws/", "/WS", "/./ws", "/x/../ws", "/ws%00",
            "http://10.0.0.160:8765/ws", "//sse", "/%73se", "/sse/", "/SSE", "/./sse",
            "/", "", "/mcp", "/message",
        ).forEach { path ->
            assertEquals("path '$path'", Decision.REJECT, decide(path))
            assertEquals("path '$path' (POST)", Decision.REJECT, decide(path, HttpMethod.Post))
        }
    }
}
