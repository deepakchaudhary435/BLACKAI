package com.blackai.sensors

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import kotlin.math.sqrt

/**
 * User-started foreground motion monitor. Motion is a rough signal, not a
 * validated danger detector. A candidate requires two distinct strong
 * linear-acceleration peaks before starting the existing audible countdown.
 */
class MotionMonitorService : Service(), SensorEventListener {
    private lateinit var sensorManager: SensorManager
    private var lastTrigger = 0L
    private var lastPeakAt = 0L
    private var peakCount = 0
    private var peakArmed = true
    private var gravity = FloatArray(3)
    private var gravityInitialized = false
    private val channelId = "blackai_motion_monitor"

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(7001, notification("Motion monitoring चालू — shake detect करने के लिए active।"))
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (accelerometer == null) {
            updateNotification("इस फोन में accelerometer उपलब्ध नहीं है। Motion monitoring बंद।")
            stopSelf()
            return
        }
        sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_GAME)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_ACCELEROMETER) return
        val values = event.values
        if (!gravityInitialized) {
            gravity = values.copyOf()
            gravityInitialized = true
            return
        }

        // Estimate gravity with a low-pass filter and subtract it.
        val alpha = 0.82f
        for (i in 0..2) gravity[i] = alpha * gravity[i] + (1f - alpha) * values[i]
        val x = values[0] - gravity[0]
        val y = values[1] - gravity[1]
        val z = values[2] - gravity[2]
        val linearMagnitude = sqrt(x * x + y * y + z * z)
        val now = SystemClock.elapsedRealtime()

        // Require a strong peak, a return to a lower level, then another
        // strong peak within a short window to filter isolated bumps.
        if (linearMagnitude < 7.0f) peakArmed = true
        if (peakArmed && linearMagnitude >= 13.5f) {
            peakArmed = false
            if (now - lastPeakAt > 1_300L) peakCount = 0
            if (now - lastPeakAt >= 180L) {
                peakCount++
                lastPeakAt = now
            }
        }

        if (peakCount >= 2 && now - lastTrigger > 15_000L) {
            lastTrigger = now
            peakCount = 0
            val prefs = getSharedPreferences("blackai_sensor_log", MODE_PRIVATE)
            val count = prefs.getInt("signal_count", 0) + 1
            val magnitudeText = String.format(java.util.Locale.ROOT, "%.1f", linearMagnitude)
            val signalText = "दो मजबूत shake peaks — " + magnitudeText + " m/s²"
            val timestamp = System.currentTimeMillis()
            val history = prefs.getString("signal_history", "") ?: ""
            val newEntry = "$timestamp|$signalText"
            val updatedHistory = (listOf(newEntry) + history.split("\n").filter { it.isNotBlank() })
                .take(10).joinToString("\n")
            prefs.edit().putInt("signal_count", count)
                .putString("last_signal", signalText).putLong("last_signal_time", timestamp)
                .putString("signal_history", updatedHistory).apply()

            val emergency = getSharedPreferences("blackai_emergency", MODE_PRIVATE)
            if (emergency.getBoolean("hands_free_sos_enabled", false)) {
                updateNotification("Shake signal मिला — 15 सेकंड SOS countdown शुरू। Cancel SOS बोलकर रद्द करें।")
                val dispatch = Intent(this, EmergencyDispatchService::class.java)
                    .setAction(EmergencyDispatchService.ACTION_TRIGGER)
                try {
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(dispatch) else startService(dispatch)
                } catch (_: Exception) {
                    updateNotification("Shake मिला, लेकिन SOS countdown service शुरू नहीं हो सकी।")
                }
            } else {
                updateNotification("Shake signal दर्ज हुआ। Automatic SOS बंद है; ऐप खोलकर जाँचें।")
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channelId, "BLACKAI Motion Safety", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }
    private fun notification(message: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channelId)
                      else Notification.Builder(this)
        return builder.setContentTitle("BLACKAI Safety").setContentText(message)
            .setSmallIcon(android.R.drawable.ic_dialog_info).setOngoing(true).build()
    }
    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(7001, notification(message))
    }
    override fun onDestroy() {
        sensorManager.unregisterListener(this)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
