package com.jarvis.app

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder

class JarvisService : Service() {
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        try {
            val channel = "jarvis"
            if (Build.VERSION.SDK_INT >= 26) {
                val mgr = getSystemService(NotificationManager::class.java)
                mgr.createNotificationChannel(NotificationChannel(channel, "Jarvis", NotificationManager.IMPORTANCE_MIN))
            }
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE)
            val n = Notification.Builder(this, channel)
                .setContentTitle("Jarvis is running")
                .setContentText("Tap to open")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(open)
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(1, n)
            }
        } catch (_: Exception) {
            stopSelf()
        }
        return START_STICKY
    }
}
