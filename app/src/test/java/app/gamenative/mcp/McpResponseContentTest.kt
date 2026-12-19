package app.gamenative.mcp

import io.ktor.http.ContentType
import io.ktor.http.content.NullBody
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpResponseContentTest {
    private fun text(body: Any): TextContent {
        val content = mcpResponseContent(body)
        assertTrue("expected TextContent, got $content", content is TextContent)
        content as TextContent
        assertTrue(content.contentType.match(ContentType.Application.Json))
        return content
    }

    @Test fun responseRendersAsJson() {
        val json = Json.parseToJsonElement(text(JSONRPCResponse(id = RequestId.NumberId(7))).text).jsonObject
        assertEquals(7L, json.getValue("id").jsonPrimitive.long)
        assertEquals("2.0", json.getValue("jsonrpc").jsonPrimitive.content)
    }

    /** What the transport's reject() sends, e.g. for a wrong Accept header. */
    @Test fun errorRendersAsJson() {
        val error = JSONRPCError(id = null, error = RPCError(code = -32000, message = "Not Acceptable: Client must accept both"))
        val json = Json.parseToJsonElement(text(error).text).jsonObject
        assertEquals("Not Acceptable: Client must accept both", json.getValue("error").jsonObject.getValue("message").jsonPrimitive.content)
    }

    @Test fun batchRendersAsArray() {
        val batch = listOf(JSONRPCResponse(id = RequestId.NumberId(1)), JSONRPCNotification(method = "notifications/x"))
        val json = Json.parseToJsonElement(text(batch).text)
        assertEquals(2, (json as JsonArray).size)
    }

    @Test fun nullBodyIsEmpty() {
        assertTrue(mcpResponseContent(NullBody) is OutgoingContent.NoContent)
    }

    @Test fun otherBodiesAreLeftAlone() {
        assertNull(mcpResponseContent("plain text"))
        assertNull(mcpResponseContent(listOf("a", "b")))
        assertNull(mcpResponseContent(emptyList<Any>()))
        assertNull(mcpResponseContent(Any()))
    }
}
