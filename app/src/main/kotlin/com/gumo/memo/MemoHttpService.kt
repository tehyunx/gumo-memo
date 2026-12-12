package com.gumo.memo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log

class MemoHttpService : Service() {

    private var server: MemoHttpServer? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(2, buildNotif())
        server = MemoHttpServer(DatabaseHelper(this), this).also {
            try {
                it.start()
                Log.d("MemoHttp", "started :8081")
            } catch (e: Exception) {
                Log.e("MemoHttp", "start failed: ${e.message}")
            }
        }
        handler.postDelayed(tick, 30_000L)
    }

    // 앱이 꺼져 있어도(상주 서비스) 5분마다 동기화 — HTTP·Provider 로 들어온 메모도 올라간다
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { MemoSync.kick(this@MemoHttpService); handler.postDelayed(this, 5 * 60_000L) }
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        server?.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int = START_STICKY

    private fun createChannel() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(
                NotificationChannel("memo_http", "구모메모 HTTP", NotificationManager.IMPORTANCE_MIN)
            )
    }

    private fun buildNotif(): Notification =
        Notification.Builder(this, "memo_http")
            .setContentTitle("구모메모 HTTP :8081")
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .build()
}
