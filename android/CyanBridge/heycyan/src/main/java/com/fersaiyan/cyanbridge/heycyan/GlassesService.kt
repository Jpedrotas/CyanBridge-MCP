package com.fersaiyan.cyanbridge.heycyan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** A user-started, non-sticky connected-device session. Service lifetime owns BLE and downloads. */
class GlassesService : Service() {
    internal lateinit var glasses: HeyCyanConnection
        private set

    internal lateinit var mcp: DeviceMcpSession
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        glasses = HeyCyanConnection(applicationContext)
        mcp = DeviceMcpSession(applicationContext, glasses.media.capture)
        glasses.keepReconnecting = { mcp.mode == DeviceMcpMode.PERMANENT }
        glasses.media.onCommitted = mcp::committed
        glasses.media.capture.onAuthorizedRecording = mcp::authorizeVoiceRecording
        scope.launch {
            snapshotFlow {
                PhoneSnapshot(glasses.connected, glasses.media.battery, glasses.media.automatic,
                    glasses.media.syncing, glasses.media.local.size)
            }.collect(mcp::snapshot)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop_recording") {
            glasses.media.capture.stopLocally()
            return START_NOT_STICKY
        }
        if (intent?.action == "stop") {
            mcp.stop()
            scope.launch {
                kotlinx.coroutines.withTimeoutOrNull(9_000) { glasses.media.capture.stopBeforeDisconnect() }
                stopSelf()
            }
            return START_NOT_STICKY
        }
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel("glasses", "Ligação HeyCyan", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, GlassesService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE,
        )
        val stopRecording = PendingIntent.getService(this, 2,
            Intent(this, GlassesService::class.java).setAction("stop_recording"), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, "glasses")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("CyanBridge HeyCyan")
            .setContentText("Sessão dos óculos e acesso MCP. Usa Terminar para revogar o acesso.")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Parar gravação", stopRecording).build())
            .addAction(Notification.Action.Builder(null, "Terminar", stop).build())
            .build()
        startForeground(1, notification)
        val firstStart = current !== this
        current = this
        if (firstStart && mcp.restorePermanent()) {
            glasses.restoreSelected()
        } else if (intent?.action !in setOf("mcp", "restore")) {
            glasses.scan()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mcp.close()
        scope.cancel()
        current = null
        glasses.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        internal var current by mutableStateOf<GlassesService?>(null)
            private set
    }
}
