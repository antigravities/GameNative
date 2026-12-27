package app.gamenative.mcp

import android.os.SystemClock
import org.json.JSONObject

/**
 * One-off launch settings requested over MCP. They are injected into the launch environment by
 * XServerScreen, or for [Request.config] into the container when it's loaded, and never saved. A
 * request is consumed by the first launch of the same app and expires after [TTL_MS], so a launch
 * that stalls can't leak into a later manual one.
 */
object McpLaunchSession {
    private const val TTL_MS = 5 * 60 * 1000L

    data class Request(
        val appId: String,
        val env: Map<String, String>,
        val wineDebug: String?,
        val captureLog: Boolean,
        /** Container config values for this launch by key, as in the .container file; null when none. */
        val config: JSONObject? = null,
        /** Exec args for this launch, null for the container's. They reach the launch by its event, this is for the record. */
        val execArgs: String? = null,
        val requestedAt: Long = SystemClock.elapsedRealtime(),
    )

    private var pending: Request? = null

    /** [Request.config] of the running session. */
    private var activeConfig: JSONObject? = null

    /** The last request that was really launched, also after its session ended; null when none since the app started. */
    @Volatile
    var lastLaunch: Request? = null
        private set

    /** App id of the running session started over MCP; null when none. */
    @Volatile
    var launchedAppId: String? = null
        private set

    @Synchronized
    fun request(request: Request) {
        pending = request
    }

    /** Returns and clears the pending request if it is for [appId] and not expired. */
    @Synchronized
    fun take(appId: String): Request? {
        val request = pending ?: return null
        if (SystemClock.elapsedRealtime() - request.requestedAt > TTL_MS) {
            pending = null
            return null
        }
        if (request.appId != appId) return null
        pending = null
        launchedAppId = appId
        activeConfig = request.config
        lastLaunch = request
        return request
    }

    @Synchronized
    fun pendingAppId(): String? =
        pending?.takeIf { SystemClock.elapsedRealtime() - it.requestedAt <= TTL_MS }?.appId

    /** The config values to use for [containerId] instead of the saved ones while it's launching or running. */
    @JvmStatic
    @Synchronized
    fun configOverrides(containerId: String): JSONObject? = when (containerId) {
        pendingAppId() -> pending?.config
        launchedAppId -> activeConfig
        else -> null
    }

    /** Called when a game session ends. */
    @Synchronized
    fun onSessionEnded() {
        launchedAppId = null
        activeConfig = null
    }
}
