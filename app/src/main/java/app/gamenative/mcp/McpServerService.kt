package app.gamenative.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.text.format.DateFormat
import androidx.compose.runtime.mutableLongStateOf
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.service.NotificationActionReceiver
import app.gamenative.ui.util.SnackbarManager
import app.gamenative.utils.LocaleHelper
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.userAgent
import io.ktor.server.response.respondText
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.header
import io.ktor.server.routing.delete
import io.ktor.util.AttributeKey
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.modelcontextprotocol.kotlin.sdk.server.SseServerTransport
import io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport
import io.modelcontextprotocol.kotlin.sdk.server.WebSocketMcpServerTransport
import java.util.concurrent.ConcurrentHashMap
import io.modelcontextprotocol.kotlin.sdk.shared.MCP_SUBPROTOCOL
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Foreground service hosting the MCP server on the LAN (`0.0.0.0:<port>`):
 *  - Streamable HTTP at `/mcp` (POST without `mcp-session-id` initializes; later requests carry it)
 *  - SSE at `/sse` (GET opens the stream, POST `/sse?sessionId=…` carries client messages)
 *  - WebSocket at `/ws`
 * Every new session (POST /mcp initialize, SSE stream, WebSocket) must be approved on the device
 * ([McpApprovals]), unless it sends `Authorization: Bearer <token>` with a token issued at an earlier
 * approval ([McpClientTokens]; returned in the GameNative-Client-Token header and the initialize instructions).
 * The service stops itself at the expiry passed to [enable] (24h after the user turns it on).
 */
class McpServerService : Service() {

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var server: EmbeddedServer<*, *>? = null
    private var expiryJob: Job? = null
    private var allowAllJob: Job? = null
    private var localized: Context? = null

    private fun text(): Context = localized ?: this

    override fun onCreate() {
        super.onCreate()
        localized = runCatching { LocaleHelper.applyLanguage(this, PrefManager.appLanguage) }.getOrNull()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val until = intent?.getLongExtra(EXTRA_UNTIL, 0L) ?: 0L
        val port = PrefManager.mcpServerPort
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                ongoingNotification(port, until),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                },
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "startForeground failed")
            shutdown()
            return START_NOT_STICKY
        }
        if (until <= System.currentTimeMillis()) {
            shutdown()
            return START_NOT_STICKY
        }

        if (server == null) startServer(port)

        expiryJob?.cancel()
        expiryJob = scope.launch {
            delay(until - System.currentTimeMillis())
            Timber.tag(TAG).i("MCP server reached its expiry; turning off")
            shutdown()
        }
        runningUntil.longValue = until
        allowAllJob?.cancel()
        allowAllJob = scope.launch { watchAllowAll(port, until) }
        return START_NOT_STICKY
    }

    /** Keeps the server notification in step with "Allow all for 15 min", and closes it when time's up. */
    private suspend fun watchAllowAll(port: Int, until: Long) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        McpApprovals.allowAll.until.collectLatest { allowAllUntil ->
            manager.notify(NOTIFICATION_ID, ongoingNotification(port, until))
            if (allowAllUntil == null) return@collectLatest
            // delay() doesn't count while the device sleeps, so look at the window's own clock again after it.
            while (McpApprovals.allowAll.current() != null) {
                delay(McpApprovals.allowAll.remainingMs().coerceAtLeast(100L))
            }
            McpApprovals.allowAll.end()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTimeout(startId: Int, fgsType: Int) {
        shutdown()
    }

    override fun onDestroy() {
        runningUntil.longValue = 0L
        PrefManager.mcpServerEnabledUntil = 0L
        // First, so ending "allow all" below can't bring the server notification back.
        allowAllJob?.cancel()
        McpApprovals.shutdown()
        val running = server
        server = null
        if (running != null) {
            // stop() blocks for the grace period; keep it off the main thread
            Thread({ runCatching { running.stop(GRACE_MS, TIMEOUT_MS) } }, "mcp-server-stop").start()
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun startServer(port: Int) {
        val appContext = applicationContext
        // Open SSE sessions by id, for routing the client's POSTs to the right one.
        val sseSessions = ConcurrentHashMap<String, SseServerTransport>()
        // Open Streamable HTTP (/mcp) sessions by their mcp-session-id. They die with the engine.
        val httpSessions = ConcurrentHashMap<String, HttpSession>()
        val engine =embeddedServer(CIO, port = port, host = "0.0.0.0") {
            install(SSE)
            install(WebSockets)

            // /mcp's transport responds with JSON-RPC objects and null bodies and expects
            // ContentNegotiation to render them; without this Ktor answers an empty 406.
            sendPipeline.intercept(ApplicationSendPipeline.Transform) { body ->
                mcpResponseContent(body)?.let { proceedWith(it) }
            }

            // Runs before routing. Only exact canonical paths get through (see McpRequestGate):
            // anything else is a 404 here, so the router can never resolve a different spelling
            // (//ws, /%77s) to a handler the gate didn't check. New sessions (POST /mcp without a
            // session id, GET /sse, /ws) need the user's approval; POST /sse?sessionId=… and /mcp
            // requests with mcp-session-id only reach an already-approved session.
            intercept(ApplicationCallPipeline.Plugins) {
                val path = call.request.path()
                val hasSessionHeader = call.request.headers.contains(MCP_SESSION_HEADER)
                when (McpRequestGate.decide(path, call.request.httpMethod, hasSessionHeader)) {
                    McpRequestGate.Decision.PASS -> return@intercept
                    McpRequestGate.Decision.REJECT -> {
                        Timber.tag(TAG).d("Rejected non-canonical request %s %s", call.request.httpMethod.value, path.take(200))
                        call.respondText("Not found", status = HttpStatusCode.NotFound)
                        finish()
                        return@intercept
                    }
                    McpRequestGate.Decision.PROMPT -> Unit
                }
                val remote = call.request.origin.remoteAddress
                // A client approved before presents its token and skips the prompt.
                if (McpClientTokens.isValid(bearerToken(call.request.headers[HttpHeaders.Authorization]))) {
                    Timber.tag(TAG).i("Connection from %s authorized by client token", remote)
                    return@intercept
                }
                val userAgent = call.request.userAgent()
                val allowed = McpApprovals.awaitConnection(appContext, remote, userAgent)
                if (!allowed) {
                    call.respondText("Connection denied on the device", status = HttpStatusCode.Forbidden)
                    finish()
                    return@intercept
                }
                // Approved: issue a long-lived token, in a header and (via the session) in the
                // initialize result's instructions, so the client can skip approval next time.
                val token = McpClientTokens.issue("${userAgent?.takeIf { it.isNotBlank() } ?: "unknown client"} @ $remote")
                call.response.headers.append(CLIENT_TOKEN_HEADER, token, safeOnly = false)
                call.attributes.put(IssuedTokenKey, token)
            }

            routing {
                // Not the SDK's mcp(path): in 0.8.4 its route(path) { mcp(block) } binds the inner
                // call to the outer Routing, so the handlers land on "/" (which the gate rejects)
                // and /sse 404s. Same behaviour as its mcpSseEndpoint / mcpPostEndpoint, on /sse.
                sse(SSE_PATH) {
                    val transport = SseServerTransport(SSE_PATH, this)
                    sseSessions[transport.sessionId] = transport
                    try {
                        val server = GameNativeMcpServer.create(appContext, call.attributes.getOrNull(IssuedTokenKey))
                        server.onClose { sseSessions.remove(transport.sessionId) }
                        server.createSession(transport)
                        awaitCancellation()
                    } finally {
                        sseSessions.remove(transport.sessionId)
                    }
                }
                post(SSE_PATH) {
                    val sessionId = call.request.queryParameters["sessionId"]
                    if (sessionId == null) {
                        call.respondText("sessionId query parameter is not provided", status = HttpStatusCode.BadRequest)
                        return@post
                    }
                    val transport = sseSessions[sessionId]
                    if (transport == null) {
                        call.respondText("Session not found", status = HttpStatusCode.NotFound)
                        return@post
                    }
                    transport.handlePostMessage(call)
                }
                // Streamable HTTP, JSON responses only (like the SDK's mcpStreamableHttp, whose
                // route is fixed at the application level). A POST without a session id opens a
                // session (approved by the gate); everything else must name an existing one.
                post(MCP_PATH) {
                    val existing = call.request.headers[MCP_SESSION_HEADER]
                    if (existing != null) {
                        val session = httpSessions[existing]
                        if (session == null) {
                            call.respondText("Session not found", status = HttpStatusCode.NotFound)
                            return@post
                        }
                        session.transport.handleRequest(null, call)
                        return@post
                    }
                    val transport = StreamableHttpServerTransport(enableJsonResponse = true)
                    transport.setOnSessionInitialized { id -> httpSessions[id] = HttpSession(transport, System.nanoTime()) }
                    transport.setOnSessionClosed { id -> httpSessions.remove(id) }
                    val server = GameNativeMcpServer.create(appContext, call.attributes.getOrNull(IssuedTokenKey))
                    server.onClose { transport.sessionId?.let(httpSessions::remove) }
                    server.createSession(transport)
                    transport.handleRequest(null, call)
                    if (transport.sessionId == null) {
                        // Not an initialize (or rejected): nothing will ever reach this session.
                        withContext(NonCancellable) { runCatching { transport.close() } }
                        return@post
                    }
                    evictOldHttpSessions(httpSessions)
                }
                delete(MCP_PATH) {
                    val id = call.request.headers[MCP_SESSION_HEADER]
                    val session = id?.let { httpSessions[it] }
                    if (session == null) {
                        call.respondText(
                            if (id == null) "Mcp-Session-Id header is required" else "Session not found",
                            status = if (id == null) HttpStatusCode.BadRequest else HttpStatusCode.NotFound,
                        )
                        return@delete
                    }
                    session.transport.handleRequest(null, call)
                }
                // No standalone server-to-client stream (the server only answers requests).
                get(MCP_PATH) {
                    call.response.header(HttpHeaders.Allow, "POST, DELETE")
                    call.respondText("Method not allowed", status = HttpStatusCode.MethodNotAllowed)
                }
                // Not the SDK's mcpWebSocket(): its route doesn't select the "mcp" subprotocol in
                // the handshake response (although its transport requires the client to offer
                // it), so spec-following clients drop the connection. protocol = … makes Ktor
                // echo Sec-WebSocket-Protocol: mcp. Body mirrors the SDK's mcpWebSocketEndpoint.
                webSocket(WS_PATH, protocol = MCP_SUBPROTOCOL) {
                    val session = GameNativeMcpServer.create(appContext, call.attributes.getOrNull(IssuedTokenKey))
                        .createSession(WebSocketMcpServerTransport(this))
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { runCatching { session.close() } }
                    }
                }
            }
        }
        server = engine
        scope.launch {
            try {
                withContext(Dispatchers.IO) { engine.start(wait = false) }
                Timber.tag(TAG).i("MCP server listening on 0.0.0.0:$port")
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "MCP server failed to start on port $port")
                SnackbarManager.show(text().getString(R.string.mcp_server_start_failed, port))
                shutdown()
            }
        }
    }

    /** A /mcp session; [openedAt] (nanoTime) picks the oldest to close past the cap. */
    private class HttpSession(val transport: StreamableHttpServerTransport, val openedAt: Long)

    /**
     * Streamable HTTP has no connection whose drop ends a session, so a client that crashes
     * leaves its session open. Keep at most [MAX_HTTP_SESSIONS], closing the oldest.
     */
    private suspend fun evictOldHttpSessions(sessions: ConcurrentHashMap<String, HttpSession>) {
        while (sessions.size > MAX_HTTP_SESSIONS) {
            val (id, oldest) = sessions.entries.minByOrNull { it.value.openedAt }?.toPair() ?: return
            if (sessions.remove(id) == null) continue
            Timber.tag(TAG).i("Closing oldest /mcp session (over $MAX_HTTP_SESSIONS open)")
            withContext(NonCancellable) { runCatching { oldest.transport.close() } }
        }
    }

    private fun shutdown() {
        expiryJob?.cancel()
        allowAllJob?.cancel()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun ongoingNotification(port: Int, until: Long): Notification {
        val context = text()
        val address = lanAddress()?.let { "http://$it:$port$MCP_PATH" }
            ?: context.getString(R.string.mcp_server_no_network, port)
        val timeFormat = DateFormat.getTimeFormat(this)
        val serverText = context.getString(R.string.mcp_server_notification_text, address, timeFormat.format(Date(until)))
        val allowAllMs = McpApprovals.allowAll.remainingMs()
        val allowingAll = allowAllMs > 0L
        val title = if (allowingAll) {
            context.getString(
                R.string.mcp_allow_all_notification_title,
                timeFormat.format(Date(System.currentTimeMillis() + allowAllMs)),
            )
        } else {
            context.getString(R.string.mcp_server_notification_title)
        }
        val content = if (allowingAll) context.getString(R.string.mcp_allow_all_notification_text, serverText) else serverText
        val stopIntent = PendingIntent.getBroadcast(
            this,
            REQUEST_STOP,
            Intent(this, NotificationActionReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setSmallIcon(smallIcon())
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .apply {
                if (allowingAll) {
                    val askAgainIntent = PendingIntent.getBroadcast(
                        this@McpServerService,
                        REQUEST_STOP,
                        Intent(this@McpServerService, NotificationActionReceiver::class.java)
                            .setAction(McpApprovals.ACTION_ASK_AGAIN),
                        PendingIntent.FLAG_IMMUTABLE,
                    )
                    addAction(0, context.getString(R.string.mcp_ask_again), askAgainIntent)
                }
            }
            .addAction(
                0,
                context.getString(if (allowingAll) R.string.mcp_server_stop_server else R.string.mcp_server_stop),
                stopIntent,
            )
            .build()
    }

    companion object {
        private const val TAG = "McpServerService"
        private const val EXTRA_UNTIL = "until"
        private const val NOTIFICATION_ID = 7399
        private const val REQUEST_STOP = 7398
        private const val GRACE_MS = 500L
        private const val TIMEOUT_MS = 2_000L
        const val CHANNEL_ID = "mcp_server"
        const val ACTION_STOP = "app.gamenative.MCP_SERVER_STOP"
        const val SSE_PATH = "/sse"
        const val MCP_PATH = "/mcp"
        private const val MCP_SESSION_HEADER = "mcp-session-id"
        const val CLIENT_TOKEN_HEADER = "GameNative-Client-Token"

        /** The token issued when this call's connection was approved, for the session's instructions. */
        private val IssuedTokenKey = AttributeKey<String>("mcpIssuedToken")

        /** The token from an `Authorization: Bearer …` header, or null. */
        internal fun bearerToken(authorization: String?): String? {
            val value = authorization?.trim() ?: return null
            if (!value.startsWith("Bearer ", ignoreCase = true)) return null
            return value.substring(7).trim().takeIf { it.isNotEmpty() }
        }
        private const val MAX_HTTP_SESSIONS = 16
        const val WS_PATH = "/ws"
        const val ENABLE_DURATION_MS = 24 * 60 * 60 * 1000L

        /** Epoch ms when the running server turns itself off; 0 when not running. */
        val runningUntil = mutableLongStateOf(0L)

        fun enable(context: Context) {
            val appContext = context.applicationContext
            createChannel(appContext)
            val until = System.currentTimeMillis() + ENABLE_DURATION_MS
            PrefManager.mcpServerEnabledUntil = until
            runningUntil.longValue = until
            try {
                ContextCompat.startForegroundService(
                    appContext,
                    Intent(appContext, McpServerService::class.java).putExtra(EXTRA_UNTIL, until),
                )
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "start failed")
                runningUntil.longValue = 0L
                PrefManager.mcpServerEnabledUntil = 0L
            }
        }

        fun disable(context: Context) {
            runningUntil.longValue = 0L
            PrefManager.mcpServerEnabledUntil = 0L
            runCatching { context.stopService(Intent(context, McpServerService::class.java)) }
                .onFailure { Timber.tag(TAG).w(it, "stop failed") }
        }

        /** First non-loopback IPv4 address, preferring Wi-Fi, for display only. */
        fun lanAddress(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedByDescending { it.name.startsWith("wlan") }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
        }.getOrNull()

        fun smallIcon(): Int =
            if (PrefManager.useAltNotificationIcon) R.drawable.ic_notification_alt else R.drawable.ic_notification

        private fun createChannel(context: Context) {
            val localized = LocaleHelper.applyLanguage(context, PrefManager.appLanguage)
            val manager = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    localized.getString(R.string.mcp_server_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) },
            )
        }
    }
}
