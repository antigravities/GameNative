package app.gamenative.mcp

import android.content.Context
import app.gamenative.BuildConfig
import app.gamenative.mcp.tools.registerComponentTools
import app.gamenative.mcp.tools.registerConfigTools
import app.gamenative.mcp.tools.registerContainerFileTools
import app.gamenative.mcp.tools.registerGameTools
import app.gamenative.mcp.tools.registerInputTools
import app.gamenative.mcp.tools.registerLaunchTools
import app.gamenative.mcp.tools.registerPerfTools
import app.gamenative.mcp.tools.registerScreenshotTools
import app.gamenative.mcp.tools.registerLogTools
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
        registerComponentTools(context)
        registerLogTools(context)
        registerContainerFileTools(context)
        registerLaunchTools(context)
        registerConfigTools(context)
        registerPerfTools(context)
        registerScreenshotTools(context)
        registerInputTools(context)
    }
}
