package com.zenit.chatapex

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telephony.SmsManager
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    enum class MicState {
        IDLE, STARTING, LISTENING, PROCESSING, COOLDOWN
    }

    companion object {
        private const val REQ_CORE_PERMISSIONS = 1001
        private const val REQ_AUDIO_PERMISSION = 1002
        private const val MIC_COOLDOWN_MS = 950L
    }

    private lateinit var webView: WebView
    private val mainHandler = Handler(Looper.getMainLooper())

    // Native SpeechRecognizer (Zero-Loop State Machine)
    private var speechRecognizer: SpeechRecognizer? = null
    private var micState: MicState = MicState.IDLE
    private var lastMicStopMs: Long = 0L
    private var lastRmsEmitMs: Long = 0L
    private var currentSpeechLang: String = "en-IN"
    private var isLiveMode: Boolean = false

    // Offline Android Hindi/English TTS Fallback
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false

    // Wake word broadcast receiver
    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ApexBackgroundService.ACTION_WAKE_WORD_DETECTED) {
                evalJs("window.onNativeWakeWord && window.onNativeWakeWord()")
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#0A0A0D")
        window.navigationBarColor = Color.parseColor("#0A0A0D")

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0A0A0D"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = false
                displayZoomControls = false
            }
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val url = request?.url?.toString() ?: return false
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        openExternalUrl(url)
                        return true
                    }
                    return false
                }
            }
            addJavascriptInterface(ApexNativeBridge(), "ApexNative")
        }

        setContentView(webView)
        tts = TextToSpeech(this, this)

        // Register wake-word broadcast receiver safely across API 26–34
        val filter = IntentFilter(ApexBackgroundService.ACTION_WAKE_WORD_DETECTED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(wakeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(wakeReceiver, filter)
        }

        // Handle back button inside WebView gracefully
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                evalJs("window.onNativeBackPress ? window.onNativeBackPress() : false")
            }
        })

        webView.loadUrl("file:///android_asset/index.html")

        // Auto-start background service if user previously enabled it
        val prefs = getSharedPreferences(ApexBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(ApexBackgroundService.KEY_BG_ENABLED, false)) {
            startApexBackgroundService(prefs.getBoolean(ApexBackgroundService.KEY_WAKE_WORD_ENABLED, false))
        }

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == ApexBackgroundService.ACTION_WAKE_WORD_DETECTED) {
            mainHandler.postDelayed({
                evalJs("window.onNativeWakeWord && window.onNativeWakeWord()")
            }, 600L)
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.language = Locale("en", "IN")
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    runOnUiThread {
                        evalJs("window.onNativeTtsStart && window.onNativeTtsStart()")
                    }
                }

                override fun onDone(utteranceId: String?) {
                    runOnUiThread {
                        evalJs("window.onNativeTtsDone && window.onNativeTtsDone()")
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    runOnUiThread {
                        evalJs("window.onNativeTtsDone && window.onNativeTtsDone()")
                    }
                }
            })
        }
    }

    override fun onPause() {
        super.onPause()
        // Release foreground mic cleanly when app goes to background so wake-word service can take over
        stopNativeSpeech(silent = true)
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(wakeReceiver)
        } catch (_: Exception) {
        }
        destroySpeechRecognizer()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    // =========================================================================
    // Native Android SpeechRecognizer (Zero-Looping Clean State Machine)
    // =========================================================================

    private fun setMicState(newState: MicState) {
        micState = newState
        evalJs("window.onNativeSpeechState && window.onNativeSpeechState(${JSONObject.quote(newState.name)})")
    }

    private fun startNativeSpeech(langTag: String) {
        runOnUiThread {
            if (micState == MicState.STARTING || micState == MicState.LISTENING) {
                return@runOnUiThread
            }

            // Enforce clean cooldown to prevent rapid restart loops
            val elapsed = System.currentTimeMillis() - lastMicStopMs
            if (elapsed < MIC_COOLDOWN_MS) {
                val wait = MIC_COOLDOWN_MS - elapsed
                setMicState(MicState.COOLDOWN)
                mainHandler.postDelayed({
                    if (micState == MicState.COOLDOWN) {
                        micState = MicState.IDLE
                        startNativeSpeech(langTag)
                    }
                }, wait)
                return@runOnUiThread
            }

            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_PERMISSION)
                evalJs("window.onNativeSpeechError && window.onNativeSpeechError(-1, ${JSONObject.quote("Microphone permission required. Please allow and tap mic again.")})")
                return@runOnUiThread
            }

            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                evalJs("window.onNativeSpeechError && window.onNativeSpeechError(-2, ${JSONObject.quote("Google Speech Recognition service is unavailable on this device.")})")
                return@runOnUiThread
            }

            // Stop offline TTS & pause background wake word before opening mic
            tts?.stop()
            ApexBackgroundService.isForegroundMicActive = true
            currentSpeechLang = langTag.ifBlank { "en-IN" }

            setMicState(MicState.STARTING)

            try {
                if (speechRecognizer == null) {
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                        setRecognitionListener(nativeRecognitionListener)
                    }
                }

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, currentSpeechLang)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, currentSpeechLang)
                    putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1000L)
                }

                speechRecognizer?.startListening(intent)
            } catch (e: Exception) {
                destroySpeechRecognizer()
                ApexBackgroundService.isForegroundMicActive = false
                lastMicStopMs = System.currentTimeMillis()
                setMicState(MicState.IDLE)
                evalJs("window.onNativeSpeechError && window.onNativeSpeechError(-3, ${JSONObject.quote(e.message ?: "Failed to start mic")})")
            }
        }
    }

    private fun stopNativeSpeech(silent: Boolean = false) {
        runOnUiThread {
            mainHandler.removeCallbacksAndMessages(null)
            try {
                speechRecognizer?.stopListening()
                speechRecognizer?.cancel()
            } catch (_: Exception) {
            }
            ApexBackgroundService.isForegroundMicActive = false
            lastMicStopMs = System.currentTimeMillis()
            if (silent) {
                micState = MicState.IDLE
            } else {
                setMicState(MicState.IDLE)
            }
        }
    }

    private fun destroySpeechRecognizer() {
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        } finally {
            speechRecognizer = null
        }
    }

    private val nativeRecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            setMicState(MicState.LISTENING)
        }

        override fun onBeginningOfSpeech() {
            setMicState(MicState.LISTENING)
        }

        override fun onRmsChanged(rmsdB: Float) {
            val now = System.currentTimeMillis()
            if (now - lastRmsEmitMs < 80L) return
            lastRmsEmitMs = now
            // Normalize roughly [-2..10] dB -> [0..1]
            val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            evalJs("window.onNativeSpeechRms && window.onNativeSpeechRms($norm)")
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            setMicState(MicState.PROCESSING)
        }

        override fun onError(error: Int) {
            ApexBackgroundService.isForegroundMicActive = false
            lastMicStopMs = System.currentTimeMillis()

            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) {
                destroySpeechRecognizer()
            }

            setMicState(MicState.IDLE)
            val msg = when (error) {
                SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
                SpeechRecognizer.ERROR_CLIENT -> "Speech client reset"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission needed"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error during speech recognition"
                SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy, cooling down"
                SpeechRecognizer.ERROR_SERVER -> "Speech server error"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
                else -> "Speech error ($error)"
            }
            evalJs("window.onNativeSpeechError && window.onNativeSpeechError($error, ${JSONObject.quote(msg)})")
        }

        override fun onResults(results: Bundle?) {
            ApexBackgroundService.isForegroundMicActive = false
            lastMicStopMs = System.currentTimeMillis()
            setMicState(MicState.IDLE)

            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val text = matches?.firstOrNull()?.trim() ?: ""
            if (text.isNotEmpty()) {
                evalJs("window.onNativeSpeechResult && window.onNativeSpeechResult(${JSONObject.quote(text)})")
            } else {
                evalJs("window.onNativeSpeechError && window.onNativeSpeechError(7, ${JSONObject.quote("NO_MATCH")})")
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            if (!partial.isNullOrEmpty()) {
                evalJs("window.onNativeSpeechPartial && window.onNativeSpeechPartial(${JSONObject.quote(partial)})")
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    // =========================================================================
    // Offline Hindi / English TTS Helper
    // =========================================================================

    private fun speakOfflineTts(text: String, preferredLang: String) {
        runOnUiThread {
            if (!ttsReady || text.isBlank()) {
                evalJs("window.onNativeTtsDone && window.onNativeTtsDone()")
                return@runOnUiThread
            }
            // Stop mic before speaking so TTS never triggers mic
            stopNativeSpeech(silent = true)

            val hasDevanagari = text.any { it in '\u0900'..'\u097F' }
            val locale = when {
                hasDevanagari || preferredLang.startsWith("hi", ignoreCase = true) -> Locale("hi", "IN")
                preferredLang.startsWith("en-US", ignoreCase = true) -> Locale.US
                else -> Locale("en", "IN")
            }
            tts?.language = locale
            tts?.setSpeechRate(1.02f)
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "apex_utt_${System.currentTimeMillis()}")
        }
    }

    // =========================================================================
    // Background Service & Permissions Helpers
    // =========================================================================

    private fun startApexBackgroundService(wakeWord: Boolean) {
        val prefs = getSharedPreferences(ApexBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(ApexBackgroundService.KEY_BG_ENABLED, true)
            .putBoolean(ApexBackgroundService.KEY_WAKE_WORD_ENABLED, wakeWord)
            .apply()

        val intent = Intent(this, ApexBackgroundService::class.java).apply {
            action = ApexBackgroundService.ACTION_START
            putExtra(ApexBackgroundService.EXTRA_WAKE_WORD_ENABLED, wakeWord)
        }
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Background Service error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopApexBackgroundService() {
        val prefs = getSharedPreferences(ApexBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(ApexBackgroundService.KEY_BG_ENABLED, false)
            .putBoolean(ApexBackgroundService.KEY_WAKE_WORD_ENABLED, false)
            .apply()

        val intent = Intent(this, ApexBackgroundService::class.java).apply {
            action = ApexBackgroundService.ACTION_STOP
        }
        startService(intent)
    }

    private fun isBatteryOptimized(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return !pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun openExternalUrl(url: String) {
        try {
            val formatted = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(formatted)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot open URL: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // Resolve contact name -> phone number if user passed a contact name instead of digits
    private fun resolvePhoneNumber(target: String): String {
        val cleaned = target.trim()
        val digitsOnly = cleaned.replace(Regex("[^+0-9]"), "")
        if (digitsOnly.length >= 7) return digitsOnly

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return cleaned
        }

        val cursor = contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%$cleaned%"),
            null
        )
        cursor?.use {
            if (it.moveToFirst()) {
                val number = it.getString(0)
                if (!number.isNullOrBlank()) return number.replace(Regex("[^+0-9]"), "")
            }
        }
        return cleaned
    }

    private fun evalJs(script: String) {
        runOnUiThread {
            webView.evaluateJavascript(script, null)
        }
    }

    // =========================================================================
    // JavaScript Native Bridge (Exposed as window.ApexNative)
    // =========================================================================

    inner class ApexNativeBridge {

        // --- Voice & TTS ---
        @JavascriptInterface
        fun startListening(langTag: String) {
            startNativeSpeech(langTag)
        }

        @JavascriptInterface
        fun stopListening() {
            stopNativeSpeech(silent = false)
        }

        @JavascriptInterface
        fun setLiveMode(active: Boolean) {
            isLiveMode = active
            if (!active) {
                stopNativeSpeech(silent = false)
            }
        }

        @JavascriptInterface
        fun speakOffline(text: String, lang: String) {
            speakOfflineTts(text, lang)
        }

        @JavascriptInterface
        fun stopSpeaking() {
            runOnUiThread { tts?.stop() }
        }

        // --- Background Service & Wake Word ---
        @JavascriptInterface
        fun setBackgroundService(enabled: Boolean) {
            runOnUiThread {
                if (enabled) {
                    val prefs = getSharedPreferences(ApexBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
                    val wake = prefs.getBoolean(ApexBackgroundService.KEY_WAKE_WORD_ENABLED, false)
                    startApexBackgroundService(wake)
                } else {
                    stopApexBackgroundService()
                }
            }
        }

        @JavascriptInterface
        fun setWakeWord(enabled: Boolean) {
            runOnUiThread {
                val prefs = getSharedPreferences(ApexBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit().putBoolean(ApexBackgroundService.KEY_WAKE_WORD_ENABLED, enabled).apply()
                if (enabled) {
                    startApexBackgroundService(true)
                } else if (ApexBackgroundService.isRunning) {
                    val intent = Intent(this@MainActivity, ApexBackgroundService::class.java).apply {
                        action = ApexBackgroundService.ACTION_UPDATE_WAKE_WORD
                        putExtra(ApexBackgroundService.EXTRA_WAKE_WORD_ENABLED, false)
                    }
                    startService(intent)
                }
            }
        }

        @JavascriptInterface
        fun getSystemStatus(): String {
            val prefs = getSharedPreferences(ApexBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
            val obj = JSONObject().apply {
                put("accessibility", ApexAccessibilityService.isServiceEnabled())
                put("backgroundService", ApexBackgroundService.isRunning)
                put("wakeWord", prefs.getBoolean(ApexBackgroundService.KEY_WAKE_WORD_ENABLED, false))
                put("batteryUnrestricted", !isBatteryOptimized())
                put("micGranted", ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                put("callGranted", ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED)
                put("smsGranted", ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED)
                put("contactsGranted", ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED)
                put("allFilesGranted", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true)
            }
            return obj.toString()
        }

        // --- One-Tap Permission Manager ---
        @JavascriptInterface
        fun openAccessibilitySettings() {
            runOnUiThread {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }

        @SuppressLint("BatteryLife")
        @JavascriptInterface
        fun openBatteryOptimizationSettings() {
            runOnUiThread {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        }

        @JavascriptInterface
        fun requestCorePermissions() {
            runOnUiThread {
                val perms = mutableListOf(
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.CALL_PHONE,
                    Manifest.permission.SEND_SMS,
                    Manifest.permission.READ_CONTACTS,
                    Manifest.permission.WRITE_CONTACTS
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    perms.add(Manifest.permission.POST_NOTIFICATIONS)
                    perms.add(Manifest.permission.READ_MEDIA_IMAGES)
                } else {
                    perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
                        perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    }
                }
                ActivityCompat.requestPermissions(this@MainActivity, perms.toTypedArray(), REQ_CORE_PERMISSIONS)
            }
        }

        @JavascriptInterface
        fun openAllFilesAccessSettings() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                } else {
                    requestCorePermissions()
                }
            }
        }

        // --- 1. WhatsApp Automation ---
        @JavascriptInterface
        fun whatsappMessage(target: String, message: String): String {
            return try {
                val resolved = resolvePhoneNumber(target)
                var phone = resolved.replace(Regex("[^0-9]"), "")
                // Default Indian country code if 10-digit number
                if (phone.length == 10) phone = "91$phone"

                val encodedMsg = URLEncoder.encode(message, "UTF-8")
                val url = if (phone.length >= 10) {
                    "https://wa.me/$phone?text=$encodedMsg"
                } else {
                    "https://wa.me/?text=$encodedMsg"
                }

                ApexAccessibilityService.instance?.scheduleWhatsAppSend(message)
                runOnUiThread {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                }
                "Opening WhatsApp for $target and automating send."
            } catch (e: Exception) {
                "WhatsApp error: ${e.message}"
            }
        }

        // --- 2. YouTube Media Control ---
        @JavascriptInterface
        fun playYoutube(query: String): String {
            return try {
                ApexAccessibilityService.instance?.scheduleYouTubePlay(query)
                runOnUiThread {
                    val intent = Intent(Intent.ACTION_SEARCH).apply {
                        setPackage("com.google.android.youtube")
                        putExtra("query", query)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        startActivity(intent)
                    } catch (_: Exception) {
                        val webUrl = "https://www.youtube.com/results?search_query=${URLEncoder.encode(query, "UTF-8")}"
                        openExternalUrl(webUrl)
                    }
                }
                "Searching and playing \"$query\" on YouTube."
            } catch (e: Exception) {
                "YouTube error: ${e.message}"
            }
        }

        // --- 3. Play Store Auto-Download ---
        @JavascriptInterface
        fun installApp(appName: String): String {
            return try {
                ApexAccessibilityService.instance?.schedulePlayStoreInstall(appName)
                runOnUiThread {
                    val uri = Uri.parse("market://search?q=${URLEncoder.encode(appName, "UTF-8")}&c=apps")
                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        setPackage("com.android.vending")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        startActivity(intent)
                    } catch (_: Exception) {
                        openExternalUrl("https://play.google.com/store/search?q=${URLEncoder.encode(appName, "UTF-8")}&c=apps")
                    }
                }
                "Opening Play Store for \"$appName\" and automating Install."
            } catch (e: Exception) {
                "Play Store error: ${e.message}"
            }
        }

        // --- 4. Calling & SMS ---
        @JavascriptInterface
        fun makeCall(target: String): String {
            return try {
                val number = resolvePhoneNumber(target)
                val hasCall = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
                runOnUiThread {
                    val action = if (hasCall) Intent.ACTION_CALL else Intent.ACTION_DIAL
                    val intent = Intent(action, Uri.parse("tel:${Uri.encode(number)}")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                }
                if (hasCall) "Calling $target ($number)." else "Opening dialer for $target ($number)."
            } catch (e: Exception) {
                "Call error: ${e.message}"
            }
        }

        @JavascriptInterface
        fun sendSms(target: String, message: String): String {
            return try {
                val number = resolvePhoneNumber(target)
                val hasSms = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
                if (hasSms) {
                    val smsManager: SmsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        getSystemService(SmsManager::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        SmsManager.getDefault()
                    }
                    val parts = smsManager.divideMessage(message)
                    smsManager.sendMultipartTextMessage(number, null, parts, null, null)
                    "SMS sent to $target ($number)."
                } else {
                    runOnUiThread {
                        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(number)}")).apply {
                            putExtra("sms_body", message)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(intent)
                    }
                    "Opened SMS app for $target (grant SMS permission for direct send)."
                }
            } catch (e: Exception) {
                "SMS error: ${e.message}"
            }
        }

        // --- 5. Contacts & Blocking ---
        @JavascriptInterface
        fun saveContact(name: String, phone: String): String {
            return try {
                val hasWrite = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED
                if (hasWrite) {
                    val ops = ArrayList<ContentProviderOperation>().apply {
                        add(
                            ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                                .build()
                        )
                        add(
                            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                                .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                                .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
                                .build()
                        )
                        add(
                            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                                .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                                .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phone)
                                .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                                .build()
                        )
                    }
                    contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                    "Saved contact \"$name\" ($phone)."
                } else {
                    runOnUiThread {
                        val intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
                            type = ContactsContract.RawContacts.CONTENT_TYPE
                            putExtra(ContactsContract.Intents.Insert.NAME, name)
                            putExtra(ContactsContract.Intents.Insert.PHONE, phone)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(intent)
                    }
                    "Opened Contacts to save \"$name\" ($phone)."
                }
            } catch (e: Exception) {
                "Save contact error: ${e.message}"
            }
        }

        @JavascriptInterface
        fun blockNumber(target: String): String {
            return try {
                val number = resolvePhoneNumber(target)
                ApexAccessibilityService.instance?.scheduleBlockNumber(number)
                runOnUiThread {
                    val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                }
                "Opening Dialer to block $target ($number) via Accessibility."
            } catch (e: Exception) {
                "Block number error: ${e.message}"
            }
        }

        // --- 6. Reels & Social Scrolling ---
        @JavascriptInterface
        fun scrollReel(platform: String, continuous: Boolean, intervalSec: Int): String {
            val svc = ApexAccessibilityService.instance
                ?: return "Enable ChatApex OS Accessibility Service to auto-scroll Reels/Shorts."

            runOnUiThread {
                when (platform.lowercase().trim()) {
                    "instagram", "insta", "reels" -> launchPackage("com.instagram.android")
                    "youtube", "shorts", "yt" -> launchPackage("com.google.android.youtube")
                }
            }

            return if (continuous) {
                svc.startContinuousReelScroll(if (intervalSec > 0) intervalSec else 12)
                "Started continuous Reel/Shorts auto-scroll (every ${if (intervalSec > 0) intervalSec else 12}s)."
            } else {
                mainHandler.postDelayed({ svc.swipeReelUp() }, if (platform.isNotBlank()) 1500L else 150L)
                "Swiped to next Reel/Short."
            }
        }

        @JavascriptInterface
        fun stopReelScroll(): String {
            ApexAccessibilityService.instance?.stopContinuousReelScroll()
            return "Stopped continuous Reel auto-scrolling."
        }

        // --- 7. Web & Topic Search + Google Flow Bridge ---
        @JavascriptInterface
        fun webSearch(query: String): String {
            val url = "https://www.google.com/search?q=${URLEncoder.encode(query, "UTF-8")}"
            runOnUiThread { openExternalUrl(url) }
            return "Searching Google for \"$query\"."
        }

        @JavascriptInterface
        fun openUrl(url: String): String {
            runOnUiThread { openExternalUrl(url) }
            return "Opening $url."
        }

        @JavascriptInterface
        fun openGoogleFlow(prompt: String): String {
            if (prompt.isNotBlank()) {
                copyToClipboard(prompt)
                ApexAccessibilityService.instance?.scheduleGoogleFlowPrompt(prompt)
            }
            runOnUiThread {
                openExternalUrl("https://labs.google/fx/tools/flow")
                if (prompt.isNotBlank()) {
                    Toast.makeText(this@MainActivity, "Prompt copied! Opening Google Flow...", Toast.LENGTH_LONG).show()
                }
            }
            return "Opened Google Flow (labs.google/fx/tools/flow) with your prompt ready."
        }

        // --- 8. Cross-AI Control (Gemini & ChatGPT) ---
        @JavascriptInterface
        fun commandAiApp(appName: String, prompt: String): String {
            val lower = appName.lowercase().trim()
            val pkg = when {
                lower.contains("gpt") || lower.contains("openai") -> "com.openai.chatgpt"
                lower.contains("gemini") || lower.contains("bard") -> "com.google.android.apps.bard"
                else -> "com.google.android.apps.bard"
            }

            copyToClipboard(prompt)
            ApexAccessibilityService.instance?.scheduleCrossAiPrompt(pkg, prompt)

            val launched = launchPackage(pkg) || (pkg == "com.google.android.apps.bard" && launchPackage("com.google.android.googlequicksearchbox"))
            return if (launched) {
                "Launched $appName and automated sending your prompt."
            } else {
                val fallbackUrl = if (pkg.contains("chatgpt")) "https://chatgpt.com/" else "https://gemini.google.com/"
                runOnUiThread { openExternalUrl(fallbackUrl) }
                "$appName app not installed; opened web version with prompt copied to clipboard."
            }
        }

        // --- 9. OS Control, Apps, Gestures, Files, Downloads, Gallery ---
        @JavascriptInterface
        fun openApp(appNameOrPkg: String): String {
            val query = appNameOrPkg.trim()
            if (launchPackage(query)) return "Opened $query."

            val pm = packageManager
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            val match = apps.firstOrNull { appInfo ->
                val label = pm.getApplicationLabel(appInfo).toString()
                label.equals(query, ignoreCase = true) || label.contains(query, ignoreCase = true)
            }
            return if (match != null && launchPackage(match.packageName)) {
                "Opened ${pm.getApplicationLabel(match)}."
            } else {
                "Could not find installed app matching \"$query\"."
            }
        }

        @JavascriptInterface
        fun tapScreen(x: Float, y: Float): String {
            val svc = ApexAccessibilityService.instance ?: return "Accessibility Service not enabled."
            svc.performTap(x, y)
            return "Tapped at ($x, $y)."
        }

        @JavascriptInterface
        fun swipeScreen(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): String {
            val svc = ApexAccessibilityService.instance ?: return "Accessibility Service not enabled."
            svc.performSwipe(x1, y1, x2, y2, durationMs)
            return "Swiped ($x1,$y1) -> ($x2,$y2)."
        }

        @JavascriptInterface
        fun typeText(text: String): String {
            val svc = ApexAccessibilityService.instance ?: return "Accessibility Service not enabled."
            val ok = svc.typeTextInFocusedField(text)
            return if (ok) "Typed text into active field." else "No editable input field focused."
        }

        @JavascriptInterface
        fun globalAction(action: String): String {
            val svc = ApexAccessibilityService.instance ?: return "Accessibility Service not enabled."
            val ok = svc.performGlobal(action)
            return if (ok) "Executed global action: $action." else "Unsupported global action: $action."
        }

        @JavascriptInterface
        fun manageFile(action: String, path: String, targetPath: String, content: String): String {
            return try {
                val baseDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "ChatApexOS")
                if (!baseDir.exists()) baseDir.mkdirs()

                fun resolveFile(p: String): File {
                    val trimmed = p.trim()
                    return if (trimmed.startsWith("/")) File(trimmed) else File(baseDir, trimmed)
                }

                val file = resolveFile(path)
                when (action.lowercase().trim()) {
                    "create_folder", "mkdir" -> {
                        file.mkdirs()
                        "Folder created: ${file.absolutePath}"
                    }
                    "create_file", "write" -> {
                        file.parentFile?.mkdirs()
                        file.writeText(content)
                        "File saved: ${file.absolutePath}"
                    }
                    "move", "rename" -> {
                        val dest = resolveFile(targetPath)
                        dest.parentFile?.mkdirs()
                        val moved = file.renameTo(dest)
                        if (moved) "Moved to ${dest.absolutePath}" else "Move failed for ${file.name}"
                    }
                    "delete", "remove" -> {
                        val deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
                        if (deleted) "Deleted ${file.absolutePath}" else "Delete failed for ${file.name}"
                    }
                    else -> "Unknown file action: $action"
                }
            } catch (e: Exception) {
                "File operation error: ${e.message}"
            }
        }

        @JavascriptInterface
        fun downloadFile(url: String, filename: String): String {
            return try {
                val safeName = filename.ifBlank { "chatapex_${System.currentTimeMillis()}" }
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    setTitle(safeName)
                    setDescription("Downloading via ChatApex OS")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeName)
                }
                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.enqueue(request)
                "Download started: $safeName"
            } catch (e: Exception) {
                "Download error: ${e.message}"
            }
        }

        @JavascriptInterface
        fun saveBase64ImageToGallery(base64Data: String, filename: String): String {
            return try {
                val cleanB64 = base64Data.substringAfter("base64,", base64Data)
                val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
                val safeName = if (filename.endsWith(".png", true) || filename.endsWith(".jpg", true)) {
                    filename
                } else {
                    "ChatApex_${System.currentTimeMillis()}.png"
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/ChatApexOS")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: return "Failed to create Gallery entry."
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                } else {
                    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "ChatApexOS")
                    if (!dir.exists()) dir.mkdirs()
                    val outFile = File(dir, safeName)
                    FileOutputStream(outFile).use { it.write(bytes) }
                }
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Saved to Gallery: $safeName", Toast.LENGTH_SHORT).show()
                }
                "Saved $safeName to Gallery (Pictures/ChatApexOS)."
            } catch (e: Exception) {
                "Gallery save error: ${e.message}"
            }
        }

        @JavascriptInterface
        fun copyToClipboard(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("ChatApex OS", text))
            }
        }

        @JavascriptInterface
        fun showToast(message: String) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun launchPackage(packageName: String): Boolean {
        return try {
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launchIntent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
