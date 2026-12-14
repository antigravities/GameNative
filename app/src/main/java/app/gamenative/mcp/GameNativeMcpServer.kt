package app.gamenative.mcp

import app.gamenative.BuildConfig
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities

/**
 * Builds the MCP [Server] handed to each new connection. The SDK answers `initialize`, `ping`
 * and `tools/list` itself; there are no tools yet, so `tools/list` returns an empty list.
 * Register tools here (via [Server.addTool]) as they are added.
 */
object GameNativeMcpServer {
    fun create(): Server = Server(
        serverInfo = Implementation(name = "GameNative", version = BuildConfig.VERSION_NAME),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = false),
            ),
        ),
    )
}
