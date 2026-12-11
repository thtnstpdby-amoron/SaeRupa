package com.photobooth.kiosk

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Foreground service that keeps the download server and the tunnel alive while the kiosk UI is
 * in front, in the background, or restarted by the system. The server and tunnel start calls are
 * idempotent, so the activity also starts them directly as a fallback.
 */
class ServerService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Net.init(applicationContext)
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "Photobooth server", NotificationManager.IMPORTANCE_LOW))
        }
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("Photobooth is running")
            .setContentText("Download links are served from this tablet")
            .setOngoing(true)
            .build()
        // 0x40000000 = FOREGROUND_SERVICE_TYPE_SPECIAL_USE (required on Android 14+)
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, 0x40000000) else startForeground(1, n)
        if (Net.isConfigured()) {
            LocalServer.start(applicationContext)
            Tunnel.start(applicationContext)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Tunnel.stop(); LocalServer.stop()
        super.onDestroy()
    }

    private companion object { const val CHANNEL = "photobooth_server" }
}
