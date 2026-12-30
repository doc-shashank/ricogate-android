package com.ricogate.mcp.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import com.ricogate.mcp.MainActivity
import com.ricogate.mcp.R
import com.ricogate.mcp.auth.PendingAuthRequest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages the persistent specialUse FGS notification (live tool call + Undo Last, Read-Only, Stop)
 * and the high-priority heads-up OAuth 2.1 consent notification (6-char verify code + Approve/Deny)
 * so users can approve Gemini @ connector requests directly over Chrome Custom Tabs.
 */
class NotificationController(private val context: Context) {

    private val nm: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun ensureChannels() {
        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE_ID,
            "Ricogate MCP Server",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent status for the user-initiated local MCP server and tunnel"
            setShowBadge(false)
        }
        val oauthChannel = NotificationChannel(
            CHANNEL_OAUTH_ID,
            "OAuth 2.1 Consent Requests",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Heads-up approval notifications with 6-character verification codes"
            enableVibration(true)
        }
        nm.createNotificationChannel(serviceChannel)
        nm.createNotificationChannel(oauthChannel)
    }

    fun buildServiceNotification(
        workspaceName: String,
        tunnelStatus: String,
        latestCallBanner: String,
        readOnlyMode: Boolean
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            context,
            REQ_OPEN_APP,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val undoIntent = serviceActionIntent(McpForegroundService.ACTION_UNDO_LAST, REQ_UNDO)
        val roIntent = serviceActionIntent(McpForegroundService.ACTION_TOGGLE_READ_ONLY, REQ_READ_ONLY)
        val stopIntent = serviceActionIntent(McpForegroundService.ACTION_STOP, REQ_STOP)

        val roLabel = if (readOnlyMode) "Read-Only: ON" else "Read-Only: OFF"
        val title = "${context.getString(R.string.app_name)} · $workspaceName"
        val sub = "$tunnelStatus · $latestCallBanner"

        return NotificationCompat.Builder(context, CHANNEL_SERVICE_ID)
            .setSmallIcon(R.drawable.ic_ricogate_tile)
            .setContentTitle(title)
            .setContentText(sub)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$tunnelStatus\n$latestCallBanner"))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Undo Last", undoIntent)
            .addAction(0, roLabel, roIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    fun updateServiceNotification(
        workspaceName: String,
        tunnelStatus: String,
        latestCallBanner: String,
        readOnlyMode: Boolean
    ) {
        try {
            nm.notify(
                NOTIF_SERVICE_ID,
                buildServiceNotification(workspaceName, tunnelStatus, latestCallBanner, readOnlyMode)
            )
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not yet granted on Android 13+
        }
    }

    fun showOAuthConsentNotification(req: PendingAuthRequest, clientName: String, workspaceName: String) {
        val approveReqCode = oauthRequestCodeCounter.getAndIncrement()
        val denyReqCode = oauthRequestCodeCounter.getAndIncrement()

        val approveIntent = foregroundServicePendingIntent(
            requestCode = approveReqCode,
            intent = Intent(context, McpForegroundService::class.java).apply {
                action = McpForegroundService.ACTION_OAUTH_APPROVE
                data = Uri.parse("ricogate://oauth/${req.reqId}/approve")
                putExtra(McpForegroundService.EXTRA_REQ_ID, req.reqId)
            }
        )
        val denyIntent = foregroundServicePendingIntent(
            requestCode = denyReqCode,
            intent = Intent(context, McpForegroundService::class.java).apply {
                action = McpForegroundService.ACTION_OAUTH_DENY
                data = Uri.parse("ricogate://oauth/${req.reqId}/deny")
                putExtra(McpForegroundService.EXTRA_REQ_ID, req.reqId)
            }
        )

        val notif = NotificationCompat.Builder(context, CHANNEL_OAUTH_ID)
            .setSmallIcon(R.drawable.ic_ricogate_tile)
            .setContentTitle("Approve $clientName · Code ${req.verifyCode}")
            .setContentText("Workspace: $workspaceName · Scope: ${req.scope}")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "Verify code ${req.verifyCode} matches the consent screen.\n" +
                        "Client: $clientName\nWorkspace: $workspaceName\nScope: ${req.scope}"
                )
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .addAction(0, "Approve", approveIntent)
            .addAction(0, "Deny", denyIntent)
            .build()

        try {
            nm.notify(oauthNotificationId(req.reqId), notif)
        } catch (_: SecurityException) {
        }
    }

    fun cancelOAuthNotification(reqId: String) {
        nm.cancel(oauthNotificationId(reqId))
    }

    private fun oauthNotificationId(reqId: String): Int = 4000 + (reqId.hashCode() and 0x3FFF)

    private fun foregroundServicePendingIntent(requestCode: Int, intent: Intent): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(context, requestCode, intent, flags)
        } else {
            PendingIntent.getService(context, requestCode, intent, flags)
        }
    }

    private fun serviceActionIntent(action: String, requestCode: Int): PendingIntent =
        foregroundServicePendingIntent(
            requestCode = requestCode,
            intent = Intent(context, McpForegroundService::class.java).apply { this.action = action }
        )

    companion object {
        const val CHANNEL_SERVICE_ID = "ricogate_mcp_service"
        const val CHANNEL_OAUTH_ID = "ricogate_mcp_oauth"
        const val NOTIF_SERVICE_ID = 2107

        private const val REQ_OPEN_APP = 100
        private const val REQ_UNDO = 101
        private const val REQ_READ_ONLY = 102
        private const val REQ_STOP = 103
        private val oauthRequestCodeCounter = AtomicInteger(10_000)
    }
}
