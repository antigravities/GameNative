package app.gamenative.mcp

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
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
 *
 * Prompts for changes can also offer "Allow all for 15 min", which opens [allowAll]: until it ends,
 * those are allowed without asking and each one leaves a silent notification with what the prompt
 * would have said. New connections and file deletes never offer it and always ask.
 */
object McpApprovals {
    private const val TAG = "McpApprovals"
    private const val CHANNEL_ID = "mcp_connection_requests"
    private const val TIMEOUT_MS = 60_000L
    private const val NOTIFICATION_ID_BASE = 7400
    private const val NOTIFICATION_ID_SPAN = 100

    private const val AUTO_CHANNEL_ID = "mcp_auto_allowed"
    private const val AUTO_GROUP = "app.gamenative.MCP_AUTO_ALLOWED"
    private const val AUTO_SUMMARY_ID = 7500
    private const val AUTO_ID_BASE = 7501

    // Android drops an app's notifications past 50; beyond this the oldest records are replaced.
    private const val AUTO_ID_SPAN = 40

    const val ACTION_ALLOW = "app.gamenative.MCP_CONNECTION_ALLOW"
    const val ACTION_DENY = "app.gamenative.MCP_CONNECTION_DENY"
    const val ACTION_ALLOW_ALL = "app.gamenative.MCP_ALLOW_ALL"
    const val ACTION_ASK_AGAIN = "app.gamenative.MCP_ASK_AGAIN"
    const val EXTRA_REQUEST_ID = "mcp_request_id"

    private enum class Decision {
        DENIED,
        ALLOWED,

        /** Allowed by [allowAll] rather than by an answer to this prompt. */
        AUTO,
    }

    private class Request(val canAllowAll: Boolean) {
        val decision = CompletableDeferred<Decision>()
    }

    private val nextId = AtomicInteger(0)
    private val nextAutoId = AtomicInteger(0)
    private val pending = ConcurrentHashMap<Int, Request>()

    /** Open while changes are allowed without asking. */
    val allowAll = AllowAllWindow(SystemClock::elapsedRealtime)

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
     * times out. [what] only goes to the log. [canAllowAll]: offer "Allow all for 15 min" too, and
     * don't ask at all while that is on.
     */
    suspend fun confirm(
        context: Context,
        title: String,
        text: String,
        what: String,
        canAllowAll: Boolean = false,
    ): Boolean {
        if (canAllowAll && allowAll.current() != null) {
            Timber.tag(TAG).i("Allowed automatically: $what")
            postAutoAllowed(context, title, text)
            return true
        }
        val id = nextId.incrementAndGet()
        val request = Request(canAllowAll)
        pending[id] = request
        val notificationId = NOTIFICATION_ID_BASE + id % NOTIFICATION_ID_SPAN
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return try {
            ensureChannel(context, manager)
            manager.notify(notificationId, buildPrompt(context, id, title, text, canAllowAll))
            Timber.tag(TAG).i("Request #$id ($what) awaiting approval")
            val decision = withTimeoutOrNull(TIMEOUT_MS) { request.decision.await() } ?: Decision.DENIED
            Timber.tag(TAG).i("Request #$id ($what): $decision")
            if (decision == Decision.AUTO) postAutoAllowed(context, title, text)
            decision != Decision.DENIED
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Approval prompt failed; denying")
            false
        } finally {
            pending.remove(id)
            manager.cancel(notificationId)
        }
    }

    /** Called from [NotificationActionReceiver] when the user taps a button on a prompt. */
    fun resolve(requestId: Int, action: String?) {
        val request = pending[requestId] ?: return
        when (action) {
            ACTION_ALLOW -> request.decision.complete(Decision.ALLOWED)
            ACTION_ALLOW_ALL -> {
                if (!request.canAllowAll) return
                Timber.tag(TAG).i("Allowing all changes for ${AllowAllWindow.DURATION_MINUTES} min")
                allowAll.start()
                request.decision.complete(Decision.ALLOWED)
                // Other changes already waiting for an answer are covered too.
                pending.values.filter { it.canAllowAll }.forEach { it.decision.complete(Decision.AUTO) }
            }
            else -> request.decision.complete(Decision.DENIED)
        }
    }

    /** Back to asking for every change, before the 15 minutes are up. */
    fun askAgain() {
        Timber.tag(TAG).i("Asking for changes again")
        allowAll.end()
    }

    /** Denies everything still waiting and ends [allowAll], when the server shuts down. */
    fun shutdown() {
        allowAll.end()
        pending.values.forEach { it.decision.complete(Decision.DENIED) }
    }

    /** Leaves a silent notification saying what was allowed without asking. */
    private fun postAutoAllowed(context: Context, title: String, text: String) {
        try {
            val localized = localized(context)
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(
                    AUTO_CHANNEL_ID,
                    localized.getString(R.string.mcp_auto_allowed_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) },
            )
            fun builder() = NotificationCompat.Builder(context, AUTO_CHANNEL_ID)
                .setSmallIcon(McpServerService.smallIcon())
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setGroup(AUTO_GROUP)
            val record = builder()
                .setContentTitle(localized.getString(R.string.mcp_auto_allowed_title, title.trimEnd('?', '？', ' ')))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .build()
            val summary = builder()
                .setContentTitle(localized.getString(R.string.mcp_auto_allowed_channel_name))
                .setStyle(
                    NotificationCompat.InboxStyle()
                        .setSummaryText(localized.getString(R.string.mcp_auto_allowed_channel_name)),
                )
                .setGroupSummary(true)
                .build()
            manager.notify(AUTO_ID_BASE + nextAutoId.getAndIncrement() % AUTO_ID_SPAN, record)
            manager.notify(AUTO_SUMMARY_ID, summary)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Couldn't post the auto-allowed notification")
        }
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

    private fun buildPrompt(context: Context, id: Int, title: String, text: String, canAllowAll: Boolean) =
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
                .apply {
                    if (canAllowAll) {
                        addAction(
                            0,
                            localized.getString(R.string.mcp_request_allow_all, AllowAllWindow.DURATION_MINUTES),
                            actionIntent(context, id, ACTION_ALLOW_ALL),
                        )
                    }
                }
                .build()
        }

    private fun actionIntent(context: Context, id: Int, action: String): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            // distinct per request so the extras don't collapse; the action already tells buttons apart
            id,
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(action)
                .putExtra(EXTRA_REQUEST_ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}
