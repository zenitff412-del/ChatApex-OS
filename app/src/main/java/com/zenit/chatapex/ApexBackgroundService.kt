package com.zenit.chatapex

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

class ApexBackgroundService : Service() {

    companion object {
        const val CHANNEL_ID = "chatapex_os_core"
        const val NOTIFICATION_ID = 7001

        const val ACTION_START = "com.zenit.chatapex.ACTION_START_BG"
        const val ACTION_STOP = "com.zenit.chatapex.ACTION_STOP_BG"
        const val ACTION_UPDATE_WAKE_WORD = "com.zenit.chatapex.ACTION_UPDATE_WAKE_WORD"
        const val ACTION_WAKE_WORD_DETECTED = "com.zenit.chatapex.ACTION_WAKE_WORD_DETECTED"
        const val EXTRA_WAKE_WORD_ENABLED = "wake_word_enabled"

        const val PREFS_NAME = "chatapex_prefs"
        const val KEY_BG_ENABLED = "bg_service_enabled"
        const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var isForegroundMicActive: Boolean = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wakeRecognizer: SpeechRecognizer? = null
    private var wakeWordEnabled = false
    private var isListeningForWake = false
    private var retryDelayMs = 2500L

    private val wakeTriggers = listOf(
        "hey apex", "ok apex", "okay apex", "hi apex", "hello apex",
        "हे एपेक्स", "ओके एपेक्स", "एपेक्स", "apex"
    )

    private val restartWakeRunnable = Runnable {
        startWakeWordLoop()
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        wakeWordEnabled = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopWakeWordEngine()
                isRunning = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_WAKE_WORD -> {
                wakeWordEnabled = intent.getBooleanExtra(EXTRA_WAKE_WORD_ENABLED, wakeWordEnabled)
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_WAKE_WORD_ENABLED, wakeWordEnabled).apply()
            }
        }

        startAsForeground()

        if (wakeWordEnabled) {
            scheduleWakeRestart(1200L)
        } else {
            stopWakeWordEngine()
        }

        return START_STICKY
    }

    override fun onDestroy() {
        stopWakeWordEngine()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startAsForeground() {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusText = if (wakeWordEnabled) {
            "Wake Word \"Hey Apex\" & Automation Engine Ready"
        } else {
            "Background Automation Engine Active"
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ChatApex OS Active")
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_apex_notification)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsType = if (hasMic && wakeWordEnabled) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMic && wakeWordEnabled) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ChatApex OS Background Engine",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps ChatApex OS automation and wake-word engine active"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    // -------------------------------------------------------------------------
    // Safe Wake Word Listener (with Anti-Loop Cooldown & Foreground Yield)
    // -------------------------------------------------------------------------

    private fun scheduleWakeRestart(delayMs: Long) {
        handler.removeCallbacks(restartWakeRunnable)
        if (!wakeWordEnabled) return
        handler.postDelayed(restartWakeRunnable, delayMs)
    }

    private fun startWakeWordLoop() {
        if (!wakeWordEnabled || isListeningForWake) return

        // Yield mic immediately when MainActivity is actively listening
        if (isForegroundMicActive) {
            scheduleWakeRestart(3000L)
            return
        }

        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic || !SpeechRecognizer.isRecognitionAvailable(this)) {
            return
        }

        try {
            if (wakeRecognizer == null) {
                wakeRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
                wakeRecognizer?.setRecognitionListener(wakeListener)
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            }
            isListeningForWake = true
            wakeRecognizer?.startListening(intent)
        } catch (_: Exception) {
            isListeningForWake = false
            resetWakeRecognizer()
            scheduleWakeRestart(4000L)
        }
    }

    private fun stopWakeWordEngine() {
        handler.removeCallbacks(restartWakeRunnable)
        isListeningForWake = false
        resetWakeRecognizer()
    }

    private fun resetWakeRecognizer() {
        try {
            wakeRecognizer?.cancel()
            wakeRecognizer?.destroy()
        } catch (_: Exception) {
        } finally {
            wakeRecognizer = null
        }
    }

    private fun checkAndTriggerWake(matches: List<String>?) {
        if (matches.isNullOrEmpty()) return
        val joined = matches.joinToString(" ").lowercase()
        val matched = wakeTriggers.any { joined.contains(it) }
        if (matched) {
            isListeningForWake = false
            resetWakeRecognizer()

            // Notify MainActivity and bring ChatApex OS to front in Voice Live Mode
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                action = ACTION_WAKE_WORD_DETECTED
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(launchIntent)
            sendBroadcast(Intent(ACTION_WAKE_WORD_DETECTED).setPackage(packageName))

            // Cooldown before resuming background wake-word polling
            scheduleWakeRestart(6000L)
        }
    }

    private val wakeListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            retryDelayMs = 2200L
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            isListeningForWake = false
        }

        override fun onError(error: Int) {
            isListeningForWake = false
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) {
                resetWakeRecognizer()
                retryDelayMs = (retryDelayMs + 1500L).coerceAtMost(8000L)
            } else {
                retryDelayMs = 2500L
            }
            scheduleWakeRestart(retryDelayMs)
        }

        override fun onResults(results: Bundle?) {
            isListeningForWake = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            checkAndTriggerWake(matches)
            if (wakeWordEnabled) {
                scheduleWakeRestart(2200L)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            checkAndTriggerWake(matches)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
