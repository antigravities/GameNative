package app.gamenative.mcp

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.gamenative.PrefManager
import app.gamenative.R
import app.gamenative.service.NotificationActionReceiver
import app.gamenative.utils.LocaleHelper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Asks the user, through a heads-up notification with Allow / Deny, whether a new MCP connection
 * may open. Every new SSE stream or WebSocket asks again: nothing is remembered. No answer within
 * [TIMEOUT_MS] counts as Deny.
 */
object McpConnectionGate {
    private const val TAG = "McpConnectionGate"
    private const val CHANNEL_ID = "mcp_connection_requests"
    private const val TIMEOUT_MS = 60_000L
    private const val NOTIFICATION_ID_BASE = 7400
    private const val NOTIFICATION_ID_SPAN = 100

    const val ACTION_ALLOW = "app.gamenative.MCP_CONNECTION_ALLOW"
    const val ACTION_DENY = "app.gamenative.MCP_CONNECTION_DENY"
    const val EXTRA_REQUEST_ID = "mcp_request_id"

    private val nextId = AtomicInteger(0)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()

    suspend fun awaitApproval(context: Context, remote: String, userAgent: String?): Boolean {
        val id = nextId.incrementAndGet()
        val decision = CompletableDeferred<Boolean>()
        pending[id] = decision
        val notificationId = notificationId(id)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return try {
            ensureChannel(context, manager)
            manager.notify(notificationId, buildRequest(context, id, remote, userAgent))
            Timber.tag(TAG).i("Connection request #$id from $remote awaiting approval")
            val allowed = withTimeoutOrNull(TIMEOUT_MS) { decision.await() } ?: false
            Timber.tag(TAG).i("Connection request #$id from $remote ${if (allowed) "allowed" else "denied"}")
            allowed
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Approval prompt failed; denying")
            false
        } finally {
            pending.remove(id)
            manager.cancel(notificationId)
        }
    }

    /** Called from [NotificationActionReceiver] when the user taps Allow or Deny. */
    fun resolve(requestId: Int, allowed: Boolean) {
        pending[requestId]?.complete(allowed)
    }

    /** Denies everything still waiting, e.g. when the server shuts down. */
    fun denyAll() {
        pending.values.forEach { it.complete(false) }
    }

    private fun notificationId(requestId: Int) = NOTIFICATION_ID_BASE + requestId % NOTIFICATION_ID_SPAN

    private fun ensureChannel(context: Context, manager: NotificationManager) {
        val localized = LocaleHelper.applyLanguage(context, PrefManager.appLanguage)
        val channel = NotificationChannel(
            CHANNEL_ID,
            localized.getString(R.string.mcp_request_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = localized.getString(R.string.mcp_request_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildRequest(context: Context, id: Int, remote: String, userAgent: String?) =
        LocaleHelper.applyLanguage(context, PrefManager.appLanguage).let { localized ->
            val client = userAgent?.takeIf { it.isNotBlank() }
                ?: localized.getString(R.string.mcp_request_unknown_client)
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(McpServerService.smallIcon())
                .setContentTitle(localized.getString(R.string.mcp_request_title))
                .setContentText(localized.getString(R.string.mcp_request_text, remote, client))
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(localized.getString(R.string.mcp_request_text, remote, client)),
                )
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setOngoing(true)
                .setAutoCancel(false)
                .setTimeoutAfter(TIMEOUT_MS)
                .addAction(0, localized.getString(R.string.mcp_request_deny), actionIntent(context, id, ACTION_DENY))
                .addAction(0, localized.getString(R.string.mcp_request_allow), actionIntent(context, id, ACTION_ALLOW))
                .build()
        }

    private fun actionIntent(context: Context, id: Int, action: String): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            // distinct request code per (request, action) so the extras don't collapse
            id * 2 + if (action == ACTION_ALLOW) 1 else 0,
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(action)
                .putExtra(EXTRA_REQUEST_ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}
