package com.goldai.analyst

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class SignalMonitorService : Service() {

    private val serviceScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var monitorJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        startAsForeground()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        if (monitorJob?.isActive != true) {
            monitorJob = serviceScope.launch {
                monitorSignals()
            }
        }

        return START_STICKY
    }

    private fun startAsForeground() {
        val notification =
            NotificationCompat.Builder(this, CHANNEL_SERVICE)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Gold AI Analyst активен")
                .setContentText("Фоновый мониторинг XAU/USD")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                SERVICE_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(
                SERVICE_NOTIFICATION_ID,
                notification
            )
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager =
                getSystemService(NotificationManager::class.java)

            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE,
                "Фоновая работа",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description =
                    "Показывает, что Gold AI Analyst проверяет рынок"
                setShowBadge(false)
            }

            val signalChannel = NotificationChannel(
                CHANNEL_SIGNALS,
                "Торговые сигналы",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description =
                    "Уведомления о новых сигналах BUY и SELL"
                enableVibration(true)
                setSound(
                    android.provider.Settings.System.DEFAULT_NOTIFICATION_URI,
                    android.media.AudioAttributes.Builder()
                        .setUsage(
                            android.media.AudioAttributes.USAGE_NOTIFICATION
                        )
                        .build()
                )
            }

            manager.createNotificationChannel(serviceChannel)
            manager.createNotificationChannel(signalChannel)
        }
    }

    private suspend fun monitorSignals() {
        while (serviceScope.isActive) {
            try {
                val json = fetchAnalysis()
                processSignal(json)
            } catch (_: Exception) {
                // Временная ошибка связи не останавливает мониторинг.
            }

            delay(POLL_INTERVAL_MS)
        }
    }

    private suspend fun fetchAnalysis(): JSONObject =
        withContext(Dispatchers.IO) {
            val connection =
                URL("$ENGINE_URL/analysis")
                    .openConnection() as HttpURLConnection

            connection.requestMethod = "GET"
            connection.connectTimeout = 7000
            connection.readTimeout = 7000
            connection.setRequestProperty(
                "Accept",
                "application/json"
            )

            try {
                JSONObject(
                    connection.inputStream.bufferedReader().use {
                        it.readText()
                    }
                )
            } finally {
                connection.disconnect()
            }
        }

    private fun processSignal(json: JSONObject) {
        val signal = json.optString(
            "signal",
            "WAIT"
        ).uppercase(Locale.US)

        val prefs = getSharedPreferences(
            PREFS_NAME,
            MODE_PRIVATE
        )

        val previousSignal = prefs.getString(
            KEY_LAST_SIGNAL,
            "WAIT"
        ) ?: "WAIT"

        if (signal != "BUY" && signal != "SELL") {
            prefs.edit()
                .putString(KEY_LAST_SIGNAL, "WAIT")
                .apply()
            return
        }

        // Не отправляем повторное уведомление для того же сигнала.
        if (signal == previousSignal) return

        val plan = json.optJSONObject("trade_plan") ?: return

        val direction = plan.optString(
            "direction",
            signal
        ).uppercase(Locale.US)

        if (direction != "BUY" && direction != "SELL") return

        val entry = plan.optDouble("entry", Double.NaN)
        val stopLoss = plan.optDouble("stop_loss", Double.NaN)

        val targets = plan.optJSONObject("take_profit")

        val tp1 = targets?.optDouble("tp1", Double.NaN) ?: Double.NaN
        val tp2 = targets?.optDouble("tp2", Double.NaN) ?: Double.NaN
        val tp3 = targets?.optDouble("tp3", Double.NaN) ?: Double.NaN

        // Не отправляем неполный торговый план.
        if (!entry.isFinite() ||
            !stopLoss.isFinite() ||
            !tp1.isFinite()
        ) {
            return
        }

        showSignalNotification(
            direction,
            entry,
            stopLoss,
            tp1,
            tp2,
            tp3
        )

        prefs.edit()
            .putString(KEY_LAST_SIGNAL, signal)
            .apply()
    }

    private fun showSignalNotification(
        direction: String,
        entry: Double,
        stopLoss: Double,
        tp1: Double,
        tp2: Double,
        tp3: Double
    ) {
        val openAppIntent =
            Intent(this, MainActivity::class.java).apply {
                flags =
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val title =
            if (direction == "BUY") {
                "Новый сигнал BUY — XAU/USD"
            } else {
                "Новый сигнал SELL — XAU/USD"
            }

        val body = buildString {
            append("Entry: ${price(entry)}  •  SL: ${price(stopLoss)}")
            append("\nTP1: ${price(tp1)}")

            if (tp2.isFinite()) {
                append("  •  TP2: ${price(tp2)}")
            }

            if (tp3.isFinite()) {
                append("  •  TP3: ${price(tp3)}")
            }
        }

        val notification =
            NotificationCompat.Builder(this, CHANNEL_SIGNALS)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(
                    "Entry ${price(entry)} • SL ${price(stopLoss)} • TP1 ${price(tp1)}"
                )
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(body)
                )
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .build()

        getSystemService(NotificationManager::class.java).notify(
            if (direction == "BUY") {
                BUY_NOTIFICATION_ID
            } else {
                SELL_NOTIFICATION_ID
            },
            notification
        )
    }

    private fun price(value: Double): String =
        String.format(Locale.US, "%.2f", value)

    override fun onDestroy() {
        monitorJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val ENGINE_URL =
            "http://127.0.0.1:5000"

        private const val POLL_INTERVAL_MS = 2000L

        private const val CHANNEL_SERVICE =
            "gold_ai_background"

        private const val CHANNEL_SIGNALS =
            "gold_ai_signals"

        private const val SERVICE_NOTIFICATION_ID = 4100
        private const val BUY_NOTIFICATION_ID = 4101
        private const val SELL_NOTIFICATION_ID = 4102

        private const val PREFS_NAME =
            "gold_ai_signal_prefs"

        private const val KEY_LAST_SIGNAL =
            "last_signal"
    }
}
