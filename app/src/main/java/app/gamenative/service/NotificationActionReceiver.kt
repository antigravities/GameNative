package app.gamenative.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.gamenative.PluviaApp
import app.gamenative.events.AndroidEvent
import app.gamenative.mcp.McpApprovals
import app.gamenative.mcp.McpServerService
import app.gamenative.service.cloud.SaveUploadService
import timber.log.Timber

/**
 * Handles user-tapped actions on foreground-service notifications.
 *
 * Previously the Exit action used `PendingIntent.getForegroundService` targeting
 * [SteamService]. That meant tapping Exit on a GOG/Epic/Amazon (or group summary)
 * notification while [SteamService] wasn't running would trigger
 * `startForegroundService(SteamService)`, but SteamService's ACTION_EXIT branch
 * never calls `startForeground(...)` — leading to a `ForegroundServiceDidNotStartInTime`
 * crash on Android 12+.
 *
 * Routing through a regular broadcast avoids the FGS contract entirely. Every
 * running service is already subscribed to [AndroidEvent.EndProcess] and stops
 * itself when the event fires.
 */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            NotificationHelper.ACTION_EXIT -> {
                Timber.d("NotificationActionReceiver: Exit tapped, broadcasting EndProcess")
                PluviaApp.events.emit(AndroidEvent.EndProcess)
            }
            NotificationHelper.ACTION_SUPPORT_STOP -> SupportReplyWatchService.stop(context)
            NotificationHelper.ACTION_CANCEL_SAVE_UPLOAD -> SaveUploadService.cancel(context)
            McpServerService.ACTION_STOP -> McpServerService.disable(context)
            McpApprovals.ACTION_ALLOW, McpApprovals.ACTION_DENY, McpApprovals.ACTION_ALLOW_ALL -> McpApprovals.resolve(
                intent.getIntExtra(McpApprovals.EXTRA_REQUEST_ID, -1),
                intent.action,
            )
            McpApprovals.ACTION_ASK_AGAIN -> McpApprovals.askAgain()
        }
    }
}
