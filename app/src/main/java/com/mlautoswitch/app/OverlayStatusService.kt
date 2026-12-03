package com.mlautoswitch.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class OverlayStatusService : Service() {

    companion object {
        private const val CHANNEL_ID = "ml_autoswitch_overlay_channel"
        private const val PROGRESS_CHANNEL_ID = "ml_autoswitch_progress_channel"
        private const val NOTIFICATION_ID = 1001
        private const val PROGRESS_NOTIFICATION_ID = 1002
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var tvOverlayProgress: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        startForeground(NOTIFICATION_ID, buildForegroundNotification(ServiceState.apkProgress.value))
        if (Settings.canDrawOverlays(this)) {
            showOverlayBadge()
        }
        observeApkProgress()
    }

    private fun observeApkProgress() {
        serviceScope.launch {
            ServiceState.apkProgress.collect { progress ->
                val summary = if (progress.totalCount == 0) {
                    "Antrean APK kosong"
                } else {
                    "Dibuka: ${progress.openedCount} · Sisa: ${progress.remainingCount}"
                }
                tvOverlayProgress?.text = summary

                val manager = getSystemService(NotificationManager::class.java)
                manager.notify(NOTIFICATION_ID, buildForegroundNotification(progress))

                if (progress.openedCount > 0 && progress.lastOpenedLabel.isNotBlank()) {
                    manager.notify(PROGRESS_NOTIFICATION_ID, buildProgressAlertNotification(progress))
                }
            }
        }
    }

    private fun showOverlayBadge() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        overlayView = LayoutInflater.from(this).inflate(R.layout.overlay_floating_badge, null)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 32
            y = 220
        }

        val tvStatus = overlayView?.findViewById<TextView>(R.id.tvOverlayStatus)
        tvOverlayProgress = overlayView?.findViewById(R.id.tvOverlayProgress)
        val btnToggle = overlayView?.findViewById<Button>(R.id.btnOverlayStop)

        tvStatus?.text = if (ServiceState.isRunning.value) "ML Monitor: AKTIF" else "ML Monitor: PAUSE"
        val currentProgress = ServiceState.apkProgress.value
        tvOverlayProgress?.text = "Dibuka: ${currentProgress.openedCount} · Sisa: ${currentProgress.remainingCount}"
        btnToggle?.text = if (ServiceState.isRunning.value) "Stop" else "Start"

        btnToggle?.setOnClickListener {
            val next = !ServiceState.isRunning.value
            ServiceState.setRunning(applicationContext, next)
            tvStatus?.text = if (next) "ML Monitor: AKTIF" else "ML Monitor: PAUSE"
            btnToggle.text = if (next) "Stop" else "Start"
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        overlayView?.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager?.updateViewLayout(overlayView, params)
                    true
                }
                else -> false
            }
        }

        windowManager?.addView(overlayView, params)
    }

    private fun buildForegroundNotification(progress: ApkProgress): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val contentText = if (progress.totalCount > 0) {
            "Dibuka: ${progress.openedCount} APK · Sisa: ${progress.remainingCount} belum dibuka"
        } else {
            "Memantau ${ServiceState.TARGET_PACKAGE} di latar belakang"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ML AutoSwitch Aktif")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun buildProgressAlertNotification(progress: ApkProgress): Notification {
        val title = "Membuka ${progress.lastOpenedLabel}"
        val body = if (progress.remainingCount == 0) {
            "Semua APK telah dibuka (${progress.openedCount}/${progress.totalCount}) · Sisa: 0"
        } else {
            "Dibuka: ${progress.openedCount} APK · Sisa: ${progress.remainingCount} belum dibuka"
        }

        return NotificationCompat.Builder(this, PROGRESS_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(android.R.drawable.ic_menu_send)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Pemantauan ML AutoSwitch",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    PROGRESS_CHANNEL_ID,
                    "Notifikasi Progres Switch APK",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        if (overlayView != null) {
            windowManager?.removeView(overlayView)
            overlayView = null
        }
    }
}
