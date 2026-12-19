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
 * Asks the user on the device, through a heads-up notification with Allow / Deny, to approve
 * something an MCP client wants: a new connection, or a change it wants to make. Prompts themselves
 * remember nothing; an approved connection is issued a client token ([McpClientTokens]) that lets
 * that client connect again without asking. No answer within [TIMEOUT_MS] counts as Deny.
 */
object McpApprovals {
    private const val TAG = "McpApprovals"
    private const val CHANNEL_ID = "mcp_connection_requests"
    private const val TIMEOUT_MS = 60_000L
    private const val NOTIFICATION_ID_BASE = 7400
    private const val NOTIFICATION_ID_SPAN = 100

    const val ACTION_ALLOW = "app.gamenative.MCP_CONNECTION_ALLOW"
    const val ACTION_DENY = "app.gamenative.MCP_CONNECTION_DENY"
    const val EXTRA_REQUEST_ID = "mcp_request_id"

    private val nextId = AtomicInteger(0)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()

    /** Approval for a new SSE stream / WebSocket from [remote]. */
    suspend fun awaitConnection(context: Context, remote: String, userAgent: String?): Boolean {
        val localized = localized(context)
        val client = userAgent?.takeIf { it.isNotBlank() } ?: localized.getString(R.string.mcp_request_unknown_client)
        return confirm(
            context,
            title = localized.getString(R.string.mcp_request_title),
            text = localized.getString(R.string.mcp_request_text, remote, client),
            what = "connection from $remote",
        )
    }

    /**
     * Shows [title] / [text] with Allow and Deny and suspends until the user answers or the prompt
     * times out. [what] only goes to the log.
     */
    suspend fun confirm(context: Context, title: String, text: String, what: String): Boolean {
        val id = nextId.incrementAndGet()
        val decision = CompletableDeferred<Boolean>()
        pending[id] = decision
        val notificationId = NOTIFICATION_ID_BASE + id % NOTIFICATION_ID_SPAN
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return try {
            ensureChannel(context, manager)
            manager.notify(notificationId, buildPrompt(context, id, title, text))
            Timber.tag(TAG).i("Request #$id ($what) awaiting approval")
            val allowed = withTimeoutOrNull(TIMEOUT_MS) { decision.await() } ?: false
            Timber.tag(TAG).i("Request #$id ($what) ${if (allowed) "allowed" else "denied"}")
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

    private fun localized(context: Context): Context = LocaleHelper.applyLanguage(context, PrefManager.appLanguage)

    private fun ensureChannel(context: Context, manager: NotificationManager) {
        val localized = localized(context)
        val channel = NotificationChannel(
            CHANNEL_ID,
            localized.getString(R.string.mcp_request_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = localized.getString(R.string.mcp_request_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildPrompt(context: Context, id: Int, title: String, text: String) =
        localized(context).let { localized ->
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(McpServerService.smallIcon())
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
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
