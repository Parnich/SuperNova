package dev.supernova.mobile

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

/**
 * Keeps an active SuperNova host/session process at foreground-service priority
 * while the user switches apps or turns the screen off. The actual TCP and
 * cryptographic work remains in the Rust core's process-wide Tokio runtime.
 */
class ConnectionForegroundService : Service() {
    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START, null -> {
                val detail = intent?.getStringExtra(EXTRA_DETAIL)
                    ?.takeIf { it.isNotBlank() }
                    ?: "Соединение активно"
                val notification = buildNotification(this, detail)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        }
        // The native host/session handles are process-local. Do not silently
        // restart a notification-only service after the process has died.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null


    companion object {
        private const val CHANNEL_ID = "supernova_active_connection"
        private const val NOTIFICATION_ID = 5099
        private const val ACTION_START = "dev.supernova.mobile.action.START_CONNECTION"
        private const val EXTRA_DETAIL = "detail"

        private fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Активное соединение SuperNova",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Показывает, что SuperNova продолжает работу в фоне"
                    setShowBadge(false)
                },
            )
        }

        private fun buildNotification(context: Context, detail: String): Notification {
            val openApp = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("SuperNova")
                .setContentText(detail)
                .setContentIntent(openApp)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
        }

        fun start(context: Context, detail: String) {
            val intent = Intent(context, ConnectionForegroundService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_DETAIL, detail)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun update(context: Context, detail: String) {
            // Update the existing notification directly. This avoids starting a
            // service again from the background, which Android may restrict.
            ensureNotificationChannel(context)
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.notify(NOTIFICATION_ID, buildNotification(context, detail))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ConnectionForegroundService::class.java))
        }
    }
}
