package com.morphos.launcher

import android.annotation.SuppressLint
import android.content.Intent
import android.content.Context
import android.content.IntentFilter
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import java.util.Locale
import android.util.Base64
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.activity.result.contract.ActivityResultContracts
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    @Volatile private var nextFilePickerMode: String = ""
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        val results: Array<Uri>? = when {
            result.resultCode != RESULT_OK || data == null -> null
            data.data != null -> arrayOf(data.data!!)
            data.clipData != null -> Array(data.clipData!!.itemCount) { i -> data.clipData!!.getItemAt(i).uri }
            else -> null
        }
        fileUploadCallback?.onReceiveValue(results)
        fileUploadCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        )

        webView = WebView(this)
        setContentView(webView)
        tts = TextToSpeech(this) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
        }

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                runOnUiThread {
                    try { request?.grant(request.resources) } catch (_: Exception) {}
                }
            }
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = callback
                return try {
                    val accept = params?.acceptTypes?.joinToString(",")?.lowercase() ?: ""
                    val isAudio = nextFilePickerMode == "audio" ||
                        accept.contains("audio") || accept.contains(".mp3") ||
                        accept.contains(".wav") || accept.contains(".m4a") ||
                        accept.contains(".ogg") || accept.contains(".aac") ||
                        accept.contains(".flac") || accept.contains(".webm")
                    nextFilePickerMode = ""
                    val allowMulti = params?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        if (isAudio) {
                            type = "audio/*"
                            putExtra(
                                Intent.EXTRA_MIME_TYPES,
                                arrayOf("audio/mpeg", "audio/wav", "audio/x-wav", "audio/mp4", "audio/m4a", "audio/ogg", "audio/aac", "audio/flac", "audio/webm", "audio/*")
                            )
                        } else {
                            type = "image/*"
                            if (allowMulti) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }
                    val title = if (isAudio) "Pick Audio File" else if (allowMulti) "Pick Photos / Folder" else "Pick Photo"
                    fileChooserLauncher.launch(Intent.createChooser(intent, title))
                    true
                } catch (_: Exception) {
                    fileUploadCallback?.onReceiveValue(null)
                    fileUploadCallback = null
                    false
                }
            }
        }
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(LauncherBridge(), "AndroidLauncher")
        webView.loadUrl("file:///android_asset/launcher.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("if(window.handleAndroidBack){window.handleAndroidBack();}", null)
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)) {
            webView.evaluateJavascript("if(window.handleAndroidHome){window.handleAndroidHome();}", null)
        }
    }

    inner class LauncherBridge {

        @JavascriptInterface
        fun getInstalledAppsJson(): String {
            val pm = packageManager
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(mainIntent, 0)
            }

            val arr = JSONArray()
            val selfPkg = packageName
            val sorted = apps.sortedBy { it.loadLabel(pm).toString().lowercase() }

            for (ri in sorted) {
                val pkg = ri.activityInfo.packageName
                if (pkg == selfPkg) continue
                val obj = JSONObject()
                obj.put("label", ri.loadLabel(pm).toString())
                obj.put("packageName", pkg)
                obj.put("icon", drawableToBase64(ri.loadIcon(pm)))
                arr.put(obj)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun launchApp(pkgName: String): Boolean {
            return try {
                val launchIntent = packageManager.getLaunchIntentForPackage(pkgName)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launchIntent)
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun openHomeSettings() {
            try {
                startActivity(Intent(Settings.ACTION_HOME_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun openAppInfo(pkgName: String) {
            try {
                val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", pkgName, null)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(i)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun uninstallApp(pkgName: String) {
            try {
                val i = Intent(Intent.ACTION_DELETE).apply {
                    data = Uri.fromParts("package", pkgName, null)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(i)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun openSystemSettings() {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun openWallpaperPicker() {
            try {
                startActivity(Intent(Intent.ACTION_SET_WALLPAPER).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun speak(text: String, langTag: String, rate: Float, pitch: Float, gender: String): Boolean {
            return try {
                val engine = tts ?: return false
                if (!ttsReady) return false
                val locale = Locale.forLanguageTag(langTag)
                val res = engine.setLanguage(locale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    return false
                }
                val baseLang = locale.language.lowercase()
                val pref = gender.lowercase()
                val matches = engine.voices?.filter { v ->
                    v.locale.language.lowercase() == baseLang
                } ?: emptyList()
                val ranked = matches.sortedByDescending { v ->
                    var score = 0
                    val nm = v.name.lowercase()
                    if (pref == "female" && (nm.contains("female") || nm.contains("-tea") || nm.contains("-teb") || nm.contains("-hia") || nm.contains("-hic") || nm.contains("-tac") || nm.contains("-knc") || nm.contains("-mlc") || nm.contains("-bna") || nm.contains("-mra") || nm.contains("-gua") || nm.contains("-ena") || nm.contains("-enc") || nm.contains("-end"))) score += 10
                    if (pref == "male" && (nm.contains("male") || nm.contains("-ted") || nm.contains("-hid") || nm.contains("-tad") || nm.contains("-knd") || nm.contains("-mld") || nm.contains("-bnd") || nm.contains("-mrd") || nm.contains("-gud") || nm.contains("-enb"))) score += 10
                    if (v.quality >= 400) score += 4
                    if (nm.contains("neural") || nm.contains("wavenet")) score += 3
                    score
                }
                if (ranked.isNotEmpty()) engine.voice = ranked.first()
                var adjPitch = pitch.coerceIn(0.65f, 1.45f)
                val pickedName = ranked.firstOrNull()?.name?.lowercase() ?: ""
                if (pref == "female" && !pickedName.contains("female") && !pickedName.contains("a") && !pickedName.contains("c")) {
                    adjPitch = (adjPitch + 0.16f).coerceAtMost(1.42f)
                }
                if (pref == "male" && !pickedName.contains("male") && !pickedName.contains("b") && !pickedName.contains("d")) {
                    adjPitch = (adjPitch - 0.14f).coerceAtLeast(0.70f)
                }
                engine.setSpeechRate(rate.coerceIn(0.70f, 1.30f))
                engine.setPitch(adjPitch)
                engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "morph_utt")
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun setNextFileMode(mode: String) {
            nextFilePickerMode = mode.lowercase()
        }

        @JavascriptInterface
        fun openTtsSettings() {
            try {
                startActivity(Intent("com.android.settings.TTS_SETTINGS").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun sendMediaKey(action: String): Boolean {
            return try {
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val keyCode = when (action.lowercase()) {
                    "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                    "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                    "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                    else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                val now = SystemClock.uptimeMillis()
                audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun getBatteryPercent(): Int {
            return try {
                val ifilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                val bStatus = registerReceiver(null, ifilter)
                val level = bStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = bStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                if (level >= 0 && scale > 0) (level * 100) / scale else 85
            } catch (_: Exception) {
                85
            }
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun drawableToBase64(drawable: Drawable): String {
        val size = 96
        val bitmap = if (drawable is BitmapDrawable && drawable.bitmap != null) {
            Bitmap.createScaledBitmap(drawable.bitmap, size, size, true)
        } else {
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
                val canvas = Canvas(it)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
            }
        }
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 85, out)
        return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
