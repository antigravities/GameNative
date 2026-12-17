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
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.modelcontextprotocol.kotlin.sdk.server.SseServerTransport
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Foreground service hosting the MCP server on the LAN (`0.0.0.0:<port>`):
 *  - SSE at `/sse` (GET opens the stream, POST `/sse?sessionId=…` carries client messages)
 *  - WebSocket at `/ws`
 * Every new SSE stream / WebSocket must be approved on the device ([McpApprovals]).
 * The service stops itself at the expiry passed to [enable] (24h after the user turns it on).
 */
class McpServerService : Service() {

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var server: EmbeddedServer<*, *>? = null
    private var expiryJob: Job? = null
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
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTimeout(startId: Int, fgsType: Int) {
        shutdown()
    }

    override fun onDestroy() {
        runningUntil.longValue = 0L
        PrefManager.mcpServerEnabledUntil = 0L
        McpApprovals.denyAll()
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
        val engine =embeddedServer(CIO, port = port, host = "0.0.0.0") {
            install(SSE)
            install(WebSockets)

            // Runs before routing. Only exact canonical paths get through (see McpRequestGate):
            // anything else is a 404 here, so the router can never resolve a different spelling
            // (//ws, /%77s) to a handler the gate didn't check. New sessions (GET /sse, /ws) need
            // the user's approval; POST /sse?sessionId=… only reaches an already-approved session.
            intercept(ApplicationCallPipeline.Plugins) {
                val path = call.request.path()
                when (McpRequestGate.decide(path, call.request.httpMethod)) {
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
                val allowed = McpApprovals.awaitConnection(appContext, remote, call.request.userAgent())
                if (!allowed) {
                    call.respondText("Connection denied on the device", status = HttpStatusCode.Forbidden)
                    finish()
                }
            }

            routing {
                // Not the SDK's mcp(path): in 0.8.4 its route(path) { mcp(block) } binds the inner
                // call to the outer Routing, so the handlers land on "/" (which the gate rejects)
                // and /sse 404s. Same behaviour as its mcpSseEndpoint / mcpPostEndpoint, on /sse.
                sse(SSE_PATH) {
                    val transport = SseServerTransport(SSE_PATH, this)
                    sseSessions[transport.sessionId] = transport
                    try {
                        val server = GameNativeMcpServer.create(appContext)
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
                // Not the SDK's mcpWebSocket(): its route doesn't select the "mcp" subprotocol in
                // the handshake response (although its transport requires the client to offer
                // it), so spec-following clients drop the connection. protocol = … makes Ktor
                // echo Sec-WebSocket-Protocol: mcp. Body mirrors the SDK's mcpWebSocketEndpoint.
                webSocket(WS_PATH, protocol = MCP_SUBPROTOCOL) {
                    val session = GameNativeMcpServer.create(appContext)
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

    private fun shutdown() {
        expiryJob?.cancel()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun ongoingNotification(port: Int, until: Long): Notification {
        val context = text()
        val address = lanAddress()?.let { "http://$it:$port$SSE_PATH" }
            ?: context.getString(R.string.mcp_server_no_network, port)
        val content = context.getString(
            R.string.mcp_server_notification_text,
            address,
            DateFormat.getTimeFormat(this).format(Date(until)),
        )
        val stopIntent = PendingIntent.getBroadcast(
            this,
            REQUEST_STOP,
            Intent(this, NotificationActionReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.mcp_server_notification_title))
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setSmallIcon(smallIcon())
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(0, context.getString(R.string.mcp_server_stop), stopIntent)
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
