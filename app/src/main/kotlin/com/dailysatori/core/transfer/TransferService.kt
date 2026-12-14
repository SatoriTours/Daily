package com.dailysatori.core.transfer

import android.app.*
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat

class TransferService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra("title") ?: "Daily Satori"
        val channel = "device-transfer"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, title, NotificationManager.IMPORTANCE_LOW))
        startForeground(21804, NotificationCompat.Builder(this, channel)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title).setOngoing(true).setOnlyAlertOnce(true).build())
        return START_NOT_STICKY
    }
}
