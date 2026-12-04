package com.zenit.chatapex

import android.Manifest
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var tts: TextToSpeech

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
        }

        val webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                request.grant(request.resources)
            }
        }
        webView.addJavascriptInterface(ApexBridge(this), "ApexNative")
        webView.loadUrl("file:///android_asset/index.html")
        setContentView(webView)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) tts.language = Locale("en", "IN")
    }

    inner class ApexBridge(private val ctx: Context) {

        @JavascriptInterface
        fun speak(text: String) {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, null)
        }

        @JavascriptInterface
        fun openApp(appName: String): String {
            val pm = ctx.packageManager
            val match = pm.getInstalledApplications(0).firstOrNull {
                pm.getApplicationLabel(it).toString().contains(appName, ignoreCase = true)
            } ?: return "App '$appName' nahi mila."
            val intent = pm.getLaunchIntentForPackage(match.packageName)
            intent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            return "Opening ${pm.getApplicationLabel(match)}"
        }

        @JavascriptInterface
        fun createFolder(name: String): String {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name)
            return if (dir.mkdirs() || dir.exists()) "Folder ready: Downloads/$name" else "Folder fail."
        }

        @JavascriptInterface
        fun createFile(name: String, content: String): String {
            val file = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name)
            file.parentFile?.mkdirs()
            file.writeText(content)
            return "File created: Downloads/$name"
        }

        @JavascriptInterface
        fun moveFile(srcName: String, dstName: String): String {
            val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val src = File(base, srcName)
            val dst = File(base, dstName)
            dst.parentFile?.mkdirs()
            return if (src.exists() && src.renameTo(dst)) "Moved to $dstName" else "Move failed."
        }

        @JavascriptInterface
        fun deleteFile(name: String): String {
            val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val target = File(base, name)
            return if (target.exists() && target.deleteRecursively()) "Deleted $name" else "Delete failed."
        }

        @JavascriptInterface
        fun downloadFile(url: String): String {
            val req = DownloadManager.Request(Uri.parse(url))
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Apex_${System.currentTimeMillis()}")
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            return "Download started."
        }

        @JavascriptInterface
        fun tap(x: Float, y: Float) {
            ApexAccessibilityService.instance?.performTap(x, y)
        }

        @JavascriptInterface
        fun swipe(x1: Float, y1: Float, x2: Float, y2: Float) {
            ApexAccessibilityService.instance?.performSwipe(x1, y1, x2, y2)
        }

        @JavascriptInterface
        fun globalAction(action: String) {
            ApexAccessibilityService.instance?.runGlobal(action)
        }
    }
}
