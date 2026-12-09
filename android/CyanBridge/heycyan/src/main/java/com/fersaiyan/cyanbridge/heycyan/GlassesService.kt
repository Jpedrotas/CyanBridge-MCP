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

/** A user-started, non-sticky connected-device session. Service lifetime owns BLE and downloads. */
class GlassesService : Service() {
    internal lateinit var glasses: HeyCyanConnection
        private set

    override fun onCreate() {
        super.onCreate()
        glasses = HeyCyanConnection(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            stopSelf()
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
        val notification = Notification.Builder(this, "glasses")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("CyanBridge HeyCyan")
            .setContentText("Sessão Bluetooth e sincronização local")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Terminar", stop).build())
            .build()
        startForeground(1, notification)
        current = this
        glasses.scan()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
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
