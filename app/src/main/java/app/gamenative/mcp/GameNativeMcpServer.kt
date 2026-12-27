package app.gamenative.mcp

import android.content.Context
import app.gamenative.BuildConfig
import app.gamenative.mcp.tools.registerComponentTools
import app.gamenative.mcp.tools.registerConfigTools
import app.gamenative.mcp.tools.registerContainerFileTools
import app.gamenative.mcp.tools.registerControllerConfigTools
import app.gamenative.mcp.tools.registerDeviceTools
import app.gamenative.mcp.tools.registerDownloadTools
import app.gamenative.mcp.tools.registerGameTools
import app.gamenative.mcp.tools.registerInputTools
import app.gamenative.mcp.tools.registerLaunchTools
import app.gamenative.mcp.tools.registerPerfTools
import app.gamenative.mcp.tools.registerProcessTools
import app.gamenative.mcp.tools.registerRegistryTools
import app.gamenative.mcp.tools.registerScreenshotTools
import app.gamenative.mcp.tools.registerSessionTools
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
    /**
     * [issuedToken]: the client token issued when this connection was approved (see
     * [McpClientTokens]); the initialize result's instructions tell the client to keep using it.
     */
    fun create(context: Context, issuedToken: String? = null): Server = Server(
        serverInfo = Implementation(name = "GameNative", version = BuildConfig.VERSION_NAME),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = false),
            ),
        ),
        instructionsProvider = issuedToken?.let { token -> { tokenInstructions(token) } },
    ) {
        registerGameTools(context)
        registerDownloadTools(context)
        registerComponentTools(context)
        registerDeviceTools(context)
        registerLogTools(context)
        registerContainerFileTools(context)
        registerLaunchTools(context)
        registerConfigTools(context)
        registerRegistryTools(context)
        registerPerfTools(context)
        registerSessionTools(context)
        registerProcessTools()
        registerScreenshotTools(context)
        registerInputTools(context)
        registerControllerConfigTools(context)
    }

    internal fun tokenInstructions(token: String): String =
        "This connection was approved on the device. To reconnect later without approval, send the header " +
            "`Authorization: Bearer $token` on new connections (POST /mcp initialize, GET /sse, or the /ws " +
            "upgrade request). It is also in this response's GameNative-Client-Token header. The token is " +
            "shown only once; save it. It stays valid until it is cleared in GameNative's settings."
}
