package app.gamenative.mcp

import android.os.SystemClock

/**
 * One-off launch settings requested over MCP. They are injected into the launch environment by
 * XServerScreen and never written to the container. A request is consumed by the first launch of
 * the same app and expires after [TTL_MS], so a launch that stalls can't leak into a later manual one.
 */
object McpLaunchSession {
    private const val TTL_MS = 5 * 60 * 1000L

    data class Request(
        val appId: String,
        val env: Map<String, String>,
        val wineDebug: String?,
        val captureLog: Boolean,
        val requestedAt: Long = SystemClock.elapsedRealtime(),
    )

    private var pending: Request? = null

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
        return request
    }

    @Synchronized
    fun pendingAppId(): String? =
        pending?.takeIf { SystemClock.elapsedRealtime() - it.requestedAt <= TTL_MS }?.appId

    /** Called when a game session ends. */
    fun onSessionEnded() {
        launchedAppId = null
    }
}
