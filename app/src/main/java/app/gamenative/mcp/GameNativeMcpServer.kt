package app.gamenative.mcp

import android.content.Context
import app.gamenative.BuildConfig
import app.gamenative.mcp.tools.registerGameTools
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities

/**
 * Builds the MCP [Server] handed to each new connection. The SDK answers `initialize`, `ping`
 * and `tools/list` itself. Tool groups live in `mcp/tools/` and are registered here.
 */
object GameNativeMcpServer {
    fun create(context: Context): Server = Server(
        serverInfo = Implementation(name = "GameNative", version = BuildConfig.VERSION_NAME),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = false),
            ),
        ),
    ) {
        registerGameTools(context)
    }
}
