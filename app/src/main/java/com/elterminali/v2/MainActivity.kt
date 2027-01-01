package com.elterminali.v2

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.MediaStore
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingCameraPhotoUri: Uri? = null
    private var pendingWidgetAction: String? = null
    private var lastVolDownMs: Long = 0L
    private var pendingApkFile: File? = null
    private var pendingVoiceTargetId: String = ""
    private var activeSpeechRecognizer: SpeechRecognizer? = null
    private var permReqStartedMs: Long = 0L
    private var mlKitTextRecognizer: TextRecognizer? = null
    private var pedoSensorMgr: SensorManager? = null
    private var pedoListener: SensorEventListener? = null
    private var pedoRunning: Boolean = false
    private var pedoGravity: Float = 9.81f
    private var pedoLastStepMs: Long = 0L
    @Volatile private var dbMeterRunning: Boolean = false
    private var dbAudioRecord: AudioRecord? = null
    private var dbMeterThread: Thread? = null
    @Volatile private var videoJobRunning: Boolean = false

    @Volatile
    private var isCheckingOrUpdating: Boolean = false

    private val unknownSourcesLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val file = pendingApkFile
            if (file != null && file.exists() &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls())
            ) {
                pendingApkFile = null
                installApkFile(file)
            } else if (file != null) {
                pendingApkFile = null
                Toast.makeText(this, "Kurulum izni verilmedi. İzin verip tekrar deneyin.", Toast.LENGTH_LONG).show()
            }
        }

    private val nativeScannerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK) {
                val code = res.data?.getStringExtra("scanned_code")?.trim().orEmpty()
                val candsJson = res.data?.getStringExtra("scanned_candidates_json")?.trim().orEmpty()
                val ocrTxt = res.data?.getStringExtra("scanned_ocr_text")?.trim().orEmpty()
                if (code.isNotEmpty()) {
                    val jsSafe = JSONObject.quote(code)
                    val jsCands = JSONObject.quote(candsJson)
                    val jsOcr = JSONObject.quote(ocrTxt)
                    try { webView.onResume(); webView.resumeTimers() } catch (_: Exception) {}
                    webView.evaluateJavascript("if(window.__onNativeBarcodeScanned) window.__onNativeBarcodeScanned($jsSafe, $jsCands, $jsOcr);", null)
                }
            }
        }

    private val voiceLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK) {
                val list = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                val spoken = list?.firstOrNull()?.trim().orEmpty()
                if (spoken.isNotEmpty() && this::webView.isInitialized) {
            try { webView.onResume(); webView.resumeTimers() } catch (_: Exception) {}
                    val qId = JSONObject.quote(pendingVoiceTargetId)
                    val qTxt = JSONObject.quote(spoken)
                    webView.evaluateJavascript("if(window.__onNativeVoiceResult) window.__onNativeVoiceResult($qId, $qTxt);", null)
                }
            }
        }

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val cb = filePathCallback
            filePathCallback = null
            if (cb == null) return@registerForActivityResult
            if (res.resultCode != RESULT_OK) {
                cb.onReceiveValue(null)
                return@registerForActivityResult
            }
            val uris = mutableListOf<Uri>()
            val data = res.data
            if (data?.clipData != null) {
                val count = data.clipData!!.itemCount
                for (i in 0 until count) {
                    data.clipData!!.getItemAt(i)?.uri?.let { uris.add(it) }
                }
            } else if (data?.data != null) {
                uris.add(data.data!!)
            } else if (pendingCameraPhotoUri != null) {
                uris.add(pendingCameraPhotoUri!!)
            }
            pendingCameraPhotoUri = null
            cb.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        }

    private val videoPickLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK) {
                val uri = res.data?.data ?: return@registerForActivityResult
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {}
                Thread {
                    val info = NativeVideoHelper.inspectVideo(this, uri).toString()
                    runOnUiThread {
                        if (this::webView.isInitialized) {
                            val q = JSONObject.quote(info)
                            webView.evaluateJavascript("if(window.__onNativeVideoPicked) window.__onNativeVideoPicked($q);", null)
                        }
                    }
                }.start()
            }
        }

    private val audioPickLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK) {
                val uri = res.data?.data ?: return@registerForActivityResult
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {}
                Thread {
                    val info = NativeVideoHelper.inspectAudio(this, uri).toString()
                    runOnUiThread {
                        if (this::webView.isInitialized) {
                            val q = JSONObject.quote(info)
                            webView.evaluateJavascript("if(window.__onNativeAudioPicked) window.__onNativeAudioPicked($q);", null)
                        }
                    }
                }.start()
            }
        }


    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BadgeHelper.ensureChannels(this)
        ensureDownloadsFolderReady()
        Thread { cleanOldCacheFiles() }.start()

        webView = WebView(this)
        setContentView(webView)

        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.allowFileAccess = true
        ws.allowContentAccess = true
        ws.mediaPlaybackRequiresUserGesture = false
        ws.cacheMode = if (isNetworkAvailable()) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_CACHE_ELSE_NETWORK
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        ws.setSupportMultipleWindows(false)

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: ""
                if (scheme == "http" || scheme == "https") {
                    val host = uri.host?.lowercase() ?: ""
                    val appHost = Uri.parse(BuildConfig.APP_URL).host?.lowercase() ?: ""
                    if (host == appHost || host.endsWith(".pages.dev") || host.endsWith(".workers.dev") || host.contains("script.google.com")) {
                        return false
                    }
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    false
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                dispatchPendingWidgetAction()
                notifyWebPermissionsChanged()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                if (!isTrustedOriginUri(request.origin)) {
                    try { request.deny() } catch (_: Exception) {}
                    return
                }
                runOnUiThread {
                    val need = mutableListOf<String>()
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                        need.add(Manifest.permission.CAMERA)
                    }
                    if (request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) &&
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                    ) {
                        need.add(Manifest.permission.RECORD_AUDIO)
                    }
                    if (need.isNotEmpty()) {
                        ActivityCompat.requestPermissions(this@MainActivity, need.toTypedArray(), 101)
                    }
                    request.grant(request.resources)
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val allowMulti = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                val isCapture = fileChooserParams?.isCaptureEnabled == true
                val accepts = fileChooserParams?.acceptTypes?.filter { !it.isNullOrBlank() }.orEmpty()
                val primaryMime = when {
                    accepts.size == 1 && accepts[0].contains("/") -> accepts[0]
                    accepts.any { it.startsWith("image") } && accepts.none { it.contains("pdf") || it.contains("text") } -> "image/*"
                    else -> "*/*"
                }

                val pickIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = primaryMime
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMulti)
                }

                var camIntent: Intent? = null
                if (primaryMime == "image/*" || isCapture) {
                    try {
                        val photoFile = File(cacheDir, "cam_${System.currentTimeMillis()}.jpg")
                        val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", photoFile)
                        pendingCameraPhotoUri = uri
                        camIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                            putExtra(MediaStore.EXTRA_OUTPUT, uri)
                            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    } catch (_: Exception) {}
                }

                val finalIntent = if (isCapture && camIntent != null) {
                    camIntent
                } else {
                    Intent(Intent.ACTION_CHOOSER).apply {
                        putExtra(Intent.EXTRA_INTENT, pickIntent)
                        if (camIntent != null) {
                            putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camIntent))
                        }
                    }
                }
                return try {
                    fileChooserLauncher.launch(finalIntent)
                    true
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }
        }

        handleIncomingIntent(intent)
        webView.loadUrl(BuildConfig.APP_URL)
        AlarmScheduler.rescheduleAll(this)
        checkApkUpdateInternal(silent = true)

        // İlk açılışta temel çalışma zamanı izinlerini (Kamera + Bildirim) sırayla sor
        if (!RksDataStore.isPermsPrompted(this)) {
            RksDataStore.setPermsPrompted(this, true)
            requestStartupRuntimePermissions()
        }
    }

    override fun onResume() {
        super.onResume()
        try {
            webView.onResume()
            webView.resumeTimers()
        } catch (_: Exception) {}
        notifyWebPermissionsChanged()
        Thread { refreshNativeBadgeAndWidgets() }.start()
    }

    override fun onPause() {
        super.onPause()
        try {
            activeSpeechRecognizer?.cancel()
            activeSpeechRecognizer?.destroy()
            activeSpeechRecognizer = null
            webView.onPause()
            webView.pauseTimers()
        } catch (_: Exception) {}
    }

    override fun onStop() {
        super.onStop()
        try {
            webView.onPause()
            webView.pauseTimers()
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        try {
            activeSpeechRecognizer?.cancel()
            activeSpeechRecognizer?.destroy()
            activeSpeechRecognizer = null
        } catch (_: Exception) {}
        try {
            mlKitTextRecognizer?.close()
            mlKitTextRecognizer = null
        } catch (_: Exception) {}
        try { NativeTesseractHelper.release() } catch (_: Exception) {}
        try { stopNativeDecibelInternal() } catch (_: Exception) {}
        try { stopNativePedometerInternal() } catch (_: Exception) {}
        try { NativePaddleOcrHelper.release() } catch (_: Exception) {}
        super.onDestroy()
    }


    private fun pedoPrefs() = getSharedPreferences("et_v2_pedometer_v88", Context.MODE_PRIVATE)

    private fun getPedoTodayKey(): String = RksDataStore.todayTrDateKey(this)

    private fun getPedoTodaySteps(): Int {
        val k = getPedoTodayKey()
        return pedoPrefs().getInt("steps_$k", 0)
    }

    private fun setPedoTodaySteps(steps: Int) {
        val k = getPedoTodayKey()
        pedoPrefs().edit().putInt("steps_$k", maxOf(0, steps)).apply()
    }

    private fun startNativePedometerInternal(): Boolean {
        if (pedoRunning) return true
        val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return false
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return false
        pedoSensorMgr = sm
        pedoGravity = 9.81f
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                val vals = event?.values ?: return
                if (vals.size < 3) return
                val mag = kotlin.math.sqrt(
                    (vals[0] * vals[0] + vals[1] * vals[1] + vals[2] * vals[2]).toDouble()
                ).toFloat()
                pedoGravity = pedoGravity * 0.88f + mag * 0.12f
                val delta = mag - pedoGravity
                val now = System.currentTimeMillis()
                if (delta > 1.75f && (now - pedoLastStepMs) > 310L) {
                    pedoLastStepMs = now
                    val next = getPedoTodaySteps() + 1
                    setPedoTodaySteps(next)
                    val dateKey = getPedoTodayKey()
                    runOnUiThread {
                        try {
                            webView.evaluateJavascript(
                                "if(window.__onNativePedometerStep) window.__onNativePedometerStep($next, ${JSONObject.quote(dateKey)});",
                                null
                            )
                        } catch (_: Exception) {}
                    }
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        pedoListener = listener
        val ok = sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_GAME)
        pedoRunning = ok
        return ok
    }

    private fun stopNativePedometerInternal() {
        try {
            val l = pedoListener
            if (l != null) pedoSensorMgr?.unregisterListener(l)
        } catch (_: Exception) {}
        pedoListener = null
        pedoRunning = false
    }


    @SuppressLint("MissingPermission")
    private fun startNativeDecibelInternal(): Boolean {
        if (dbMeterRunning) return true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permReqStartedMs = System.currentTimeMillis()
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 105)
            return false
        }
        return try {
            val sr = 16000
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val bufSize = maxOf(minBuf, 2048)
            val ar = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sr,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
            if (ar.state != AudioRecord.STATE_INITIALIZED) {
                try { ar.release() } catch (_: Exception) {}
                return false
            }
            dbAudioRecord = ar
            dbMeterRunning = true
            ar.startRecording()
            val th = Thread {
                val samples = ShortArray(1024)
                var smoothDb = 35.0
                var lastEmit = 0L
                try {
                    while (dbMeterRunning) {
                        val read = ar.read(samples, 0, samples.size)
                        if (read > 0) {
                            var sq = 0.0
                            for (i in 0 until read) {
                                val v = samples[i].toDouble() / 32768.0
                                sq += v * v
                            }
                            val rms = kotlin.math.sqrt(sq / read)
                            val instDb = if (rms > 0.00001) (20.0 * kotlin.math.log10(rms) + 96.0) else 22.0
                            smoothDb = smoothDb * 0.65 + instDb.coerceIn(18.0, 118.0) * 0.35
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 85L) {
                                lastEmit = now
                                val outDb = kotlin.math.round(smoothDb).toInt()
                                runOnUiThread {
                                    if (this::webView.isInitialized && dbMeterRunning) {
                                        webView.evaluateJavascript(
                                            "if(window.__onNativeDecibelLevel) window.__onNativeDecibelLevel($outDb);",
                                            null
                                        )
                                    }
                                }
                            }
                        } else {
                            Thread.sleep(25L)
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { ar.stop() } catch (_: Exception) {}
                    try { ar.release() } catch (_: Exception) {}
                }
            }
            dbMeterThread = th
            th.start()
            true
        } catch (_: Exception) {
            stopNativeDecibelInternal()
            false
        }
    }

    private fun stopNativeDecibelInternal() {
        dbMeterRunning = false
        try { dbAudioRecord?.stop() } catch (_: Exception) {}
        try { dbAudioRecord?.release() } catch (_: Exception) {}
        dbAudioRecord = null
        dbMeterThread = null
    }

    private fun createMinimalDarkCoverJpegBytes(): ByteArray {
        val sz = 512
        val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.parseColor("#090D16"))
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1E293B")
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        c.drawRoundRect(RectF(36f, 36f, sz - 36f, sz - 36f), 44f, 44f, ringPaint)
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.FILL
        }
        val heights = intArrayOf(58, 120, 196, 148, 224, 148, 196, 120, 58)
        val barW = 18f
        val gap = 16f
        val totalW = heights.size * barW + (heights.size - 1) * gap
        var x = (sz - totalW) / 2f
        for (h in heights) {
            val top = (sz - h) / 2f
            c.drawRoundRect(RectF(x, top, x + barW, top + h), 9f, 9f, barPaint)
            x += barW + gap
        }
        val baos = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 88, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun ensureMinimalAudioCoverInSeslerFolder() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rel = Environment.DIRECTORY_DOWNLOADS + "/ElTerminali/Sesler/"
                val proj = arrayOf(MediaStore.Downloads._ID)
                val sel = "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?"
                val exists = contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    proj,
                    sel,
                    arrayOf("AlbumArt.jpg", rel),
                    null
                )?.use { it.moveToFirst() } ?: false
                if (!exists) {
                    val cv = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, "AlbumArt.jpg")
                        put(MediaStore.Downloads.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ElTerminali/Sesler")
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { it.write(createMinimalDarkCoverJpegBytes()) }
                    }
                }
            } else {
                val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "ElTerminali/Sesler").apply { mkdirs() }
                val cover = File(dir, "AlbumArt.jpg")
                if (!cover.exists()) {
                    FileOutputStream(cover).use { it.write(createMinimalDarkCoverJpegBytes()) }
                }
            }
        } catch (_: Exception) {}
    }

    private fun saveTempFileToDownloads(tempFile: File, finalName: String, mimeType: String): Pair<Uri?, String> {
        val safeName = finalName.replace(Regex("[^A-Za-z0-9._\\-ğüşöçıİĞÜŞÖÇ ]"), "_")
        val displayPath = "İndirilenler/ElTerminali/$safeName"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ElTerminali")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { os ->
                        tempFile.inputStream().use { ins -> ins.copyTo(os) }
                    }
                }
                Pair(uri, displayPath)
            } else {
                val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "ElTerminali").apply { mkdirs() }
                val outF = File(dir, safeName)
                tempFile.copyTo(outF, overwrite = true)
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", outF)
                Pair(uri, displayPath)
            }
        } catch (_: Exception) {
            Pair(null, displayPath)
        }
    }

    private fun isTrustedOriginUri(uri: Uri?): Boolean {
        val host = uri?.host?.lowercase() ?: return false
        val appHost = Uri.parse(BuildConfig.APP_URL).host?.lowercase() ?: ""
        return host == appHost || host.endsWith(".pages.dev") || host.endsWith(".workers.dev")
    }

    private fun isTrustedApkUrl(url: String): Boolean {
        val u = url.trim()
        if (!u.startsWith("https://")) return false
        return try {
            val parsed = Uri.parse(u)
            val h = parsed.host?.lowercase() ?: ""
            val path = parsed.path?.lowercase() ?: ""
            (h == "github.com" && path.startsWith("/can942/")) ||
                h == "objects.githubusercontent.com" ||
                h == "release-assets.githubusercontent.com"
        } catch (_: Exception) {
            false
        }
    }

    private fun sanitizeCacheFileName(raw: String, fallback: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace("..", "_")
            .replace(Regex("[^A-Za-z0-9._\\-ğüşöçıİĞÜŞÖÇ ]"), "_")
            .trim()
            .take(80)
        return if (base.isBlank() || base.startsWith(".")) fallback else base
    }

    private fun safeCacheFile(rawName: String, fallback: String): File {
        val safe = sanitizeCacheFileName(rawName, fallback)
        val f = File(cacheDir, safe)
        return try {
            val cDir = cacheDir.canonicalPath
            val cFile = f.canonicalPath
            if (cFile.startsWith(cDir + File.separator)) f else File(cacheDir, fallback)
        } catch (_: Exception) {
            File(cacheDir, fallback)
        }
    }

    private fun cleanOldCacheFiles() {
        try {
            val cutoff = System.currentTimeMillis() - 6L * 3600L * 1000L
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff) {
                    val n = f.name.lowercase()
                    if (n.startsWith("cam_") || n.startsWith("ek_") || n.endsWith(".xls") || n.endsWith(".xlsx") || n.endsWith(".et2") || n.endsWith(".jpg") || n.endsWith(".png")) {
                        try { f.delete() } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: Exception) {}
    }

    @Synchronized
    private fun getSharedMlKitRecognizer(): TextRecognizer {
        val cur = mlKitTextRecognizer
        if (cur != null) return cur
        val created = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        mlKitTextRecognizer = created
        return created
    }

    private fun refreshNativeBadgeAndWidgets() {
        if (RksDataStore.isWiped(this)) return
        val sum = RksDataStore.computeLiveSummary(this, daysBefore = 0, onlyReturnable = false)
        val top = sum.urgentItems.take(2).joinToString(", ") { it.name }
        BadgeHelper.updateIconRksBadge(this, sum.urgentCount, top)
        RksWidgetProvider.refreshAllWidgets(this)
    }

    private fun openAppDetailsSettings(hintMsg: String) {
        Toast.makeText(this, hintMsg, Toast.LENGTH_LONG).show()
        try {
            val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } catch (_: Exception) {}
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        notifyWebPermissionsChanged()
        val elapsed = System.currentTimeMillis() - permReqStartedMs
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (requestCode == 103) {
            if (granted) {
                launchSpeechRecognizerNow()
            } else if (elapsed < 450L) {
                openAppDetailsSettings("İzinler → Mikrofon iznini açıp geri dönün")
            } else {
                Toast.makeText(this, "Sesle yazma için mikrofon izni gerekli", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (requestCode == 105) {
            if (granted) {
                val started = startNativeDecibelInternal()
                if (started && this::webView.isInitialized) {
                    webView.evaluateJavascript("if(window.__onNativeDecibelState) window.__onNativeDecibelState(true);", null)
                }
            } else if (elapsed < 450L) {
                openAppDetailsSettings("İzinler → Mikrofon iznini açıp geri dönün")
            } else {
                Toast.makeText(this, "Desibel ölçümü için mikrofon izni gerekli", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if ((requestCode == 101 || requestCode == 102 || requestCode == 104) && !granted && elapsed < 450L) {
            val lbl = when (requestCode) {
                101 -> "Kamera"
                102 -> "Bildirim"
                else -> "Mikrofon"
            }
            openAppDetailsSettings("Android tekrar sormadı — İzinler → $lbl iznini açıp geri dönün")
        }
        if (granted) refreshNativeBadgeAndWidgets()
    }

    private fun launchSpeechRecognizerNow() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "tr-TR")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Ürün adı veya barkod söyleyin...")
            if (!isNetworkAvailable()) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }
        try {
            voiceLauncher.launch(intent)
            return
        } catch (_: Exception) {}

        // Yedek: Google ses penceresi yoksa doğrudan Android içi SpeechRecognizer motorunu başlat!
        try {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                Toast.makeText(this, "Cihazda ses tanıma motoru kapalı — klavye mikrofonunu kullanabilirsin.", Toast.LENGTH_LONG).show()
                return
            }
            activeSpeechRecognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(this)
            activeSpeechRecognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Toast.makeText(this@MainActivity, "Dinleniyor... Konuşun", Toast.LENGTH_SHORT).show()
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    try { sr.destroy() } catch (_: Exception) {}; if (activeSpeechRecognizer === sr) activeSpeechRecognizer = null
                    Toast.makeText(this@MainActivity, "Ses algılanamadı, tekrar deneyin.", Toast.LENGTH_SHORT).show()
                }
                override fun onResults(results: Bundle?) {
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val spoken = list?.firstOrNull()?.trim().orEmpty()
                    try { sr.destroy() } catch (_: Exception) {}; if (activeSpeechRecognizer === sr) activeSpeechRecognizer = null
                    if (spoken.isNotEmpty() && this@MainActivity::webView.isInitialized) {
                        val qId = JSONObject.quote(pendingVoiceTargetId)
                        val qTxt = JSONObject.quote(spoken)
                        webView.evaluateJavascript("if(window.__onNativeVoiceResult) window.__onNativeVoiceResult($qId, $qTxt);", null)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            sr.startListening(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Sesle yazma başlatılamadı.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun notifyWebPermissionsChanged() {
        if (!this::webView.isInitialized) return
        runOnUiThread {
            webView.evaluateJavascript("if(window.__onNativeResumePermissions) window.__onNativeResumePermissions();", null)
        }
    }

    private fun requestStartupRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 109)
        }
    }

    private fun ensureDownloadsFolderReady() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                val pub = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ElTerminali")
                if (!pub.exists()) pub.mkdirs()
                val appDir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "ElTerminali")
                if (!appDir.exists()) appDir.mkdirs()
            }
        } catch (_: Exception) {}
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
        dispatchPendingWidgetAction()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val act = intent?.getStringExtra("widget_action")
        if (!act.isNullOrBlank()) {
            pendingWidgetAction = act
        }
    }

    private fun dispatchPendingWidgetAction() {
        val act = pendingWidgetAction ?: return
        pendingWidgetAction = null
        if (act == "cam") {
            nativeScannerLauncher.launch(Intent(this, NativeScannerActivity::class.java))
            return
        }
        val jsSafe = JSONObject.quote(act)
        webView.postDelayed({
            webView.evaluateJavascript(
                "(function _runAct(n){if(window.onNativeWidgetAction){window.onNativeWidgetAction($jsSafe);}else if(n>0){setTimeout(function(){_runAct(n-1);},200);}})(15);",
                null
            )
        }, 350)
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun openUrlFollowingRedirects(urlStr: String, connectTimeoutMs: Int, readTimeoutMs: Int): HttpURLConnection {
        var currentUrl = urlStr
        var redirects = 0
        while (redirects < 6) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", "ElTerminaliV2/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val code = conn.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Yönlendirme adresi boş")
                currentUrl = URL(URL(currentUrl), loc).toString()
                redirects++
            } else {
                return conn
            }
        }
        throw IllegalStateException("Çok fazla yönlendirme")
    }

    private fun checkApkUpdateInternal(silent: Boolean) {
        if (!isNetworkAvailable()) {
            if (!silent) {
                runOnUiThread {
                    Toast.makeText(this, "İnternet bağlantısı yok, güncelleme kontrol edilemedi.", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        if (isCheckingOrUpdating) {
            if (!silent) {
                runOnUiThread {
                    Toast.makeText(this, "Güncelleme kontrolü zaten sürüyor...", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }

        isCheckingOrUpdating = true
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val checkUrl = "${BuildConfig.UPDATE_JSON_URL}?t=${System.currentTimeMillis()}"
                conn = openUrlFollowingRedirects(checkUrl, 6000, 6000)
                if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("HTTP ${conn.responseCode}")
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val obj = JSONObject(body)
                val remoteCode = obj.optInt("versionCode", 0)
                val remoteName = obj.optString("versionName", remoteCode.toString())
                val apkUrl = obj.optString("apkUrl", "").trim()

                if (remoteCode > BuildConfig.VERSION_CODE && isTrustedApkUrl(apkUrl)) {
                    runOnUiThread {
                        isCheckingOrUpdating = false
                        if (!isFinishing && !isDestroyed) {
                            showUpdateDialog(remoteName, apkUrl)
                        }
                    }
                } else {
                    isCheckingOrUpdating = false
                    if (!silent) {
                        runOnUiThread {
                            Toast.makeText(this, "APK zaten güncel (v${BuildConfig.VERSION_NAME})", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (_: Exception) {
                isCheckingOrUpdating = false
                if (!silent) {
                    runOnUiThread {
                        Toast.makeText(this, "Güncelleme sunucusuna ulaşılamadı.", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    private fun showUpdateDialog(remoteName: String, apkUrl: String) {
        AlertDialog.Builder(this)
            .setTitle("Yeni Sürüm Hazır (v$remoteName)")
            .setMessage("Mevcut sürüm: v${BuildConfig.VERSION_NAME}\nYeni sürüm: v$remoteName\n\nWidget ve uygulama güncellemelerini yüklemek için şimdi güncelleyebilirsiniz.")
            .setPositiveButton("Şimdi Güncelle") { _, _ ->
                downloadAndInstallApk(remoteName, apkUrl)
            }
            .setNegativeButton("Sonra", null)
            .show()
    }

    private fun downloadAndInstallApk(remoteName: String, apkUrl: String) {
        if (isCheckingOrUpdating) return
        isCheckingOrUpdating = true

        val pad = (20 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val statusTv = TextView(this).apply {
            text = "v$remoteName indiriliyor..."
            textSize = 15f
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        layout.addView(statusTv)
        layout.addView(bar)

        val progressDialog = AlertDialog.Builder(this)
            .setTitle("APK Güncelleniyor")
            .setView(layout)
            .setCancelable(false)
            .create()
        progressDialog.show()

        Thread {
            var conn: HttpURLConnection? = null
            try {
                conn = openUrlFollowingRedirects("$apkUrl?t=${System.currentTimeMillis()}", 10000, 30000)
                if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("HTTP ${conn.responseCode}")
                }
                val totalBytes = conn.contentLengthLong
                val apkFile = File(cacheDir, "update_el_terminali.apk")
                if (apkFile.exists()) apkFile.delete()

                var downloaded = 0L
                var lastUiUpdate = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(apkFile).use { output ->
                        val buffer = ByteArray(16384)
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdate > 150L) {
                                lastUiUpdate = now
                                val mb = downloaded / (1024f * 1024f)
                                runOnUiThread {
                                    if (totalBytes > 0L) {
                                        val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                        bar.isIndeterminate = false
                                        bar.progress = pct
                                        statusTv.text = String.format("v%s indiriliyor... %%%d (%.1f MB)", remoteName, pct, mb)
                                    } else {
                                        statusTv.text = String.format("v%s indiriliyor... (%.1f MB)", remoteName, mb)
                                    }
                                }
                            }
                        }
                    }
                }

                if (downloaded < 100_000L) {
                    throw IllegalStateException("İndirilen APK dosyası eksik")
                }

                runOnUiThread {
                    if (progressDialog.isShowing) progressDialog.dismiss()
                    isCheckingOrUpdating = false
                    if (!isFinishing && !isDestroyed) {
                        triggerApkInstall(apkFile)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (progressDialog.isShowing) progressDialog.dismiss()
                    isCheckingOrUpdating = false
                    Toast.makeText(this, "İndirme başarısız: ${e.message ?: "bağlantı hatası"}", Toast.LENGTH_LONG).show()
                }
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    private fun triggerApkInstall(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingApkFile = apkFile
            AlertDialog.Builder(this)
                .setTitle("Kurulum İzni Gerekli")
                .setMessage("Uygulama içinden güncelleme yapabilmek için bir defaya mahsus 'Bu kaynaktan izin ver' seçeneğini açıp geri dönün.")
                .setPositiveButton("İzin Ver") { _, _ ->
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                        unknownSourcesLauncher.launch(intent)
                    } catch (_: Exception) {
                        pendingApkFile = null
                        Toast.makeText(this, "İzin ekranı açılamadı.", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("İptal") { _, _ ->
                    pendingApkFile = null
                }
                .show()
        } else {
            installApkFile(apkFile)
        }
    }

    private fun installApkFile(apkFile: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Kurulum başlatılamadı: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val now = System.currentTimeMillis()
            if (now - lastVolDownMs < 650L) {
                lastVolDownMs = 0L
                nativeScannerLauncher.launch(Intent(this, NativeScannerActivity::class.java))
                return true
            }
            lastVolDownMs = now
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun getAppInfoJson(): String {
            return JSONObject().apply {
                put("isApk", true)
                put("versionName", BuildConfig.VERSION_NAME)
                put("versionCode", BuildConfig.VERSION_CODE)
                put("bridgeVer", 91)
                put("hasNativeTesseract", true)
                put("hasNativePaddle", true)
                put("hasNativePedometer", true)
                put("hasNativeDecibel", true)
                put("hasNativeVideoEditor", true)
                put("hasUpdater", true)
                put("hasVoice", true)
                put("hasHybridOcr", true)
                put("has4Widgets", true)
                put("hasDownloadsFolder", true)
                put("mlKitOcr", true)
                put("mlKitBarcode", true)
                put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            }.toString()
        }

        @JavascriptInterface
        fun checkApkUpdate() {
            checkApkUpdateInternal(silent = false)
        }

        @JavascriptInterface
        fun checkApkUpdate(silent: Boolean) {
            checkApkUpdateInternal(silent = silent)
        }

        @JavascriptInterface
        fun setServerTimeOffset(offsetMs: Long) {
            RksDataStore.saveServerTimeOffset(this@MainActivity, offsetMs)
            AlarmScheduler.rescheduleAll(this@MainActivity)
        }

        @JavascriptInterface
        fun syncQuickShortcuts(jsonStr: String) {
            RksDataStore.saveQuickShortcutsJson(this@MainActivity, jsonStr)
            runOnUiThread {
                try { ShortcutsWidgetProvider.refreshAll(this@MainActivity) } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun startNativePedometer(): Boolean {
            return startNativePedometerInternal()
        }

        @JavascriptInterface
        fun stopNativePedometer() {
            stopNativePedometerInternal()
        }

        @JavascriptInterface
        fun getNativePedometerJson(): String {
            return JSONObject().apply {
                put("steps", getPedoTodaySteps())
                put("running", pedoRunning)
                put("dateKey", getPedoTodayKey())
            }.toString()
        }

        @JavascriptInterface
        fun resetNativePedometer() {
            setPedoTodaySteps(0)
        }
        @JavascriptInterface
        fun startNativeDecibelMeter(): Boolean {
            return startNativeDecibelInternal()
        }

        @JavascriptInterface
        fun stopNativeDecibelMeter() {
            stopNativeDecibelInternal()
        }

        @JavascriptInterface
        fun isNativeDecibelRunning(): Boolean {
            return dbMeterRunning
        }

        @JavascriptInterface
        fun pickVideoForEditor() {
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "video/*"
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                    videoPickLauncher.launch(i)
                } catch (_: Exception) {
                    try {
                        val i2 = Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "video/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                        }
                        videoPickLauncher.launch(i2)
                    } catch (_: Exception) {
                        Toast.makeText(this@MainActivity, "Video seçici açılamadı", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun pickAudioForVideoEditor() {
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "audio/*"
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                    audioPickLauncher.launch(i)
                } catch (_: Exception) {
                    try {
                        val i2 = Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "audio/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                        }
                        audioPickLauncher.launch(i2)
                    } catch (_: Exception) {
                        Toast.makeText(this@MainActivity, "Ses seçici açılamadı", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun processVideoTrimMix(
            videoUriStr: String,
            startMs: Long,
            endMs: Long,
            audioMode: String,
            audioUriStr: String,
            outBaseName: String
        ) {
            if (videoJobRunning) return
            videoJobRunning = true
            Thread {
                val tmpOut = File(cacheDir, "et_vid_out_${System.currentTimeMillis()}.mp4")
                try {
                    val vUri = Uri.parse(videoUriStr)
                    val aUri = if (audioUriStr.isNotBlank()) Uri.parse(audioUriStr) else null
                    val emitProg: (Int, String) -> Unit = { pct, msg ->
                        runOnUiThread {
                            if (this@MainActivity::webView.isInitialized) {
                                val qm = JSONObject.quote(msg)
                                webView.evaluateJavascript("if(window.__onNativeVideoProgress) window.__onNativeVideoProgress($pct, $qm);", null)
                            }
                        }
                    }
                    val (ok, msg) = NativeVideoHelper.trimAndMixVideo(
                        this@MainActivity, vUri, startMs, endMs, audioMode, aUri, tmpOut, emitProg
                    )
                    if (!ok || !tmpOut.exists() || tmpOut.length() < 100L) {
                        val errJson = JSONObject().apply { put("ok", false); put("error", msg) }.toString()
                        runOnUiThread {
                            val qe = JSONObject.quote(errJson)
                            webView.evaluateJavascript("if(window.__onNativeVideoDone) window.__onNativeVideoDone($qe);", null)
                        }
                    } else {
                        val cleanBase = outBaseName.ifBlank { "Video" }.replace(Regex("[^A-Za-z0-9._\\-ğüşöçıİĞÜŞÖÇ ]"), "_").take(45)
                        val finalFileName = "${cleanBase}_duzenli_${System.currentTimeMillis() % 10000}.mp4"
                        val (savedUri, displayPath) = saveTempFileToDownloads(tmpOut, finalFileName, "video/mp4")
                        val info = JSONObject().apply {
                            put("ok", savedUri != null)
                            put("fileName", finalFileName)
                            put("displayPath", displayPath)
                            put("uriStr", savedUri?.toString() ?: "")
                            put("mimeType", "video/mp4")
                            if (savedUri == null) put("error", "Video İndirilenler klasörüne yazılamadı.")
                        }.toString()
                        runOnUiThread {
                            val qInfo = JSONObject.quote(info)
                            if (savedUri != null) {
                                webView.evaluateJavascript("if(window.__onNativeFileSaved) window.__onNativeFileSaved($qInfo);", null)
                            }
                            webView.evaluateJavascript("if(window.__onNativeVideoDone) window.__onNativeVideoDone($qInfo);", null)
                        }
                    }
                } catch (e: Exception) {
                    val errJson = JSONObject().apply { put("ok", false); put("error", e.message ?: "Hata") }.toString()
                    runOnUiThread {
                        val qe = JSONObject.quote(errJson)
                        webView.evaluateJavascript("if(window.__onNativeVideoDone) window.__onNativeVideoDone($qe);", null)
                    }
                } finally {
                    try { tmpOut.delete() } catch (_: Exception) {}
                    videoJobRunning = false
                }
            }.start()
        }

        @JavascriptInterface
        fun setBadgeEnabled(enabled: Boolean) {
            RksDataStore.setBadgeEnabled(this@MainActivity, enabled)
            val sum = RksDataStore.computeLiveSummary(this@MainActivity, daysBefore = 0, onlyReturnable = false)
            val top = sum.urgentItems.take(2).joinToString(", ") { it.name }
            BadgeHelper.updateIconRksBadge(this@MainActivity, sum.urgentCount, top)
        }

        @JavascriptInterface
        fun syncLocalRksSnapshot(jsonStr: String) {
            Thread {
                try {
                    RksDataStore.saveRksSnapshot(this@MainActivity, jsonStr)
                    val sum = RksDataStore.computeLiveSummary(this@MainActivity, daysBefore = 0, onlyReturnable = false)
                    val top = sum.urgentItems.take(2).joinToString(", ") { it.name }
                    BadgeHelper.updateIconRksBadge(this@MainActivity, sum.urgentCount, top)
                    RksWidgetProvider.refreshAllWidgets(this@MainActivity)
                } catch (_: Exception) {}
            }.start()
        }

        @JavascriptInterface
        fun syncWidgetAndLockData(jsonStr: String) {
            Thread {
                try {
                    RksDataStore.saveWidgetPayload(this@MainActivity, jsonStr)
                    val obj = JSONObject(jsonStr)
                    val urg = obj.optInt("urgentCount", 0)
                    val arr = obj.optJSONArray("items")
                    val top = if (arr != null && arr.length() > 0) arr.optJSONObject(0)?.optString("name", "").orEmpty() else ""
                    BadgeHelper.updateIconRksBadge(this@MainActivity, urg, top)
                    RksWidgetProvider.refreshAllWidgets(this@MainActivity)
                } catch (_: Exception) {}
            }.start()
        }

        @JavascriptInterface
        fun setNotifAlertMode(mode: String) {
            RksDataStore.setAlertMode(this@MainActivity, mode)
        }

        @JavascriptInterface
        fun getNotifAlertMode(): String = RksDataStore.getAlertMode(this@MainActivity)

        @JavascriptInterface
        fun scheduleLocalRksNotifications(timesCsv: String, daysBefore: Int, enabled: Boolean, onlyRet: Boolean) {
            RksDataStore.saveAlarmConfig(this@MainActivity, timesCsv, daysBefore, enabled, onlyRet)
            AlarmScheduler.rescheduleAll(this@MainActivity)
        }

        @JavascriptInterface
        fun scheduleLocalRksNotifications(timesCsv: String, daysBefore: Int, enabled: Boolean) {
            scheduleLocalRksNotifications(timesCsv, daysBefore, enabled, false)
        }

        @JavascriptInterface
        fun testLocalRksNotification(title: String, body: String) {
            BadgeHelper.postLoudAlarmNotification(this@MainActivity, title, body, 1)
        }

        @JavascriptInterface
        fun setLockBarEnabled(enabled: Boolean, mode: String) {
            RksDataStore.saveLockBar(this@MainActivity, enabled, mode)
            val sum = RksDataStore.computeLiveSummary(this@MainActivity, daysBefore = 0, onlyReturnable = false)
            val top = sum.urgentItems.take(2).joinToString(", ") { it.name }
            BadgeHelper.updateIconRksBadge(this@MainActivity, sum.urgentCount, top)
        }

        @JavascriptInterface
        fun setMaxBrightness(on: Boolean) {
            runOnUiThread {
                val lp = window.attributes
                lp.screenBrightness = if (on) 1.0f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = lp
            }
        }

        @JavascriptInterface
        fun setSystemAlarm(hour: Int, minute: Int, message: String, daysCsv: String) {
            runOnUiThread {
                try {
                    val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
                        putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
                        putExtra(AlarmClock.EXTRA_MESSAGE, message)
                        putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    }
                    startActivity(i)
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Saat uygulaması açılamadı", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun startNativeBarcodeScan() {
            runOnUiThread {
                nativeScannerLauncher.launch(Intent(this@MainActivity, NativeScannerActivity::class.java))
            }
        }

        @JavascriptInterface
        fun startVoiceInput(targetInputId: String) {
            runOnUiThread {
                pendingVoiceTargetId = targetInputId
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    permReqStartedMs = System.currentTimeMillis()
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.RECORD_AUDIO), 103)
                } else {
                    launchSpeechRecognizerNow()
                }
            }
        }

        @JavascriptInterface
        fun requestMicPermission() {
            runOnUiThread {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    permReqStartedMs = System.currentTimeMillis()
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.RECORD_AUDIO), 104)
                } else {
                    Toast.makeText(this@MainActivity, "Mikrofon izni zaten açık ✓", Toast.LENGTH_SHORT).show()
                    notifyWebPermissionsChanged()
                }
            }
        }

        @JavascriptInterface
        fun openAppSettings() {
            runOnUiThread {
                openAppDetailsSettings("Uygulama İzinleri açıldı")
            }
        }

        @JavascriptInterface
        fun openDownloadsFolder() {
            runOnUiThread {
                // 1) Android Dosyalar uygulamasında doğrudan Download/ElTerminali klasörünü açmayı dene
                try {
                    val docUri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2FElTerminali")
                    val i1 = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(docUri, "vnd.android.document/directory")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(i1)
                    return@runOnUiThread
                } catch (_: Exception) {}

                // 2) Sistem İndirilenler ekranı
                try {
                    startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return@runOnUiThread
                } catch (_: Exception) {}

                // 3) Harici depolama kök klasörü
                try {
                    val rootUri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload")
                    val i3 = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(rootUri, "vnd.android.document/directory")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(i3)
                    return@runOnUiThread
                } catch (_: Exception) {}

                Toast.makeText(this@MainActivity, "Dosyalarım → İndirilenler → ElTerminali klasöründen açabilirsiniz.", Toast.LENGTH_LONG).show()
            }
        }

        @JavascriptInterface
        fun shareSavedFile(uriStr: String, mimeType: String) {
            runOnUiThread {
                try {
                    val uri = Uri.parse(uriStr)
                    val i = Intent(Intent.ACTION_SEND).apply {
                        type = mimeType.ifBlank { "*/*" }
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(i, "Dosyayı Paylaş / Aç"))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Dosya paylaşılamadı.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun ocrImageBase64(base64Str: String, callbackId: String) {
            Thread {
                try {
                    val bytes = Base64.decode(base64Str, Base64.DEFAULT)
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: throw IllegalArgumentException("Görsel çözülemedi")
                    val img = InputImage.fromBitmap(bmp, 0)
                    val recognizer = getSharedMlKitRecognizer()
                    recognizer.process(img)
                        .addOnSuccessListener { visionText ->
                            val linesArr = JSONArray()
                            val wordsArr = JSONArray()
                            for (block in visionText.textBlocks) {
                                for (line in block.lines) {
                                    val lb = line.boundingBox
                                    val lObj = JSONObject().apply {
                                        put("text", line.text)
                                        put("bbox", JSONObject().apply {
                                            put("x0", lb?.left ?: 0)
                                            put("y0", lb?.top ?: 0)
                                            put("x1", lb?.right ?: 0)
                                            put("y1", lb?.bottom ?: 0)
                                        })
                                    }
                                    linesArr.put(lObj)
                                    for (el in line.elements) {
                                        val eb = el.boundingBox
                                        val wObj = JSONObject().apply {
                                            put("text", el.text)
                                            put("confidence", 92)
                                            put("bbox", JSONObject().apply {
                                                put("x0", eb?.left ?: 0)
                                                put("y0", eb?.top ?: 0)
                                                put("x1", eb?.right ?: 0)
                                                put("y1", eb?.bottom ?: 0)
                                            })
                                        }
                                        wordsArr.put(wObj)
                                    }
                                }
                            }
                            val resp = JSONObject().apply {
                                put("ok", true)
                                put("text", visionText.text)
                                put("lines", linesArr)
                                put("words", wordsArr)
                                put("confidence", 92)
                            }.toString()
                            deliverOcrResult(callbackId, resp)
                        }
                        .addOnFailureListener { err ->
                            val resp = JSONObject().apply {
                                put("ok", false)
                                put("error", err.message ?: "ML Kit hata")
                            }.toString()
                            deliverOcrResult(callbackId, resp)
                        }
                        .addOnCompleteListener {
                            try { if (!bmp.isRecycled) bmp.recycle() } catch (_: Exception) {}
                        }
                } catch (e: Exception) {
                    val resp = JSONObject().apply {
                        put("ok", false)
                        put("error", e.message ?: "OCR hata")
                    }.toString()
                    deliverOcrResult(callbackId, resp)
                }
            }.start()
        }

        private fun deliverOcrResult(cbId: String, jsonStr: String) {
            runOnUiThread {
                val qId = JSONObject.quote(cbId)
                val qJson = JSONObject.quote(jsonStr)
                webView.evaluateJavascript("if(window.__nativeOcrCallback) window.__nativeOcrCallback($qId, $qJson);", null)
            }
        }

        @JavascriptInterface
        fun ocrTesseractBatchJson(itemsJson: String, callbackId: String) {
            Thread {
                val respStr = try {
                    val arr = JSONArray(itemsJson)
                    NativeTesseractHelper.recognizeBatch(this@MainActivity, arr).toString()
                } catch (e: Throwable) {
                    JSONObject().apply {
                        put("ok", false)
                        put("fallback", true)
                        put("error", e.message ?: "Tesseract batch hata")
                    }.toString()
                }
                runOnUiThread {
                    val qId = JSONObject.quote(callbackId)
                    val qJson = JSONObject.quote(respStr)
                    webView.evaluateJavascript("if(window.__nativeTessCallback) window.__nativeTessCallback($qId, $qJson);", null)
                }
            }.start()
        }

        @JavascriptInterface
        fun ocrPaddleCellsBatchJson(itemsJson: String, callbackId: String) {
            Thread {
                val respStr = try {
                    val arr = JSONArray(itemsJson)
                    NativePaddleOcrHelper.recognizeCellsBatch(this@MainActivity, arr).toString()
                } catch (e: Throwable) {
                    JSONObject().apply {
                        put("ok", false)
                        put("fallback", true)
                        put("error", e.message ?: "PaddleOCR batch hata")
                    }.toString()
                }
                runOnUiThread {
                    val qId = JSONObject.quote(callbackId)
                    val qJson = JSONObject.quote(respStr)
                    webView.evaluateJavascript("if(window.__nativePaddleCallback) window.__nativePaddleCallback($qId, $qJson);", null)
                }
            }.start()
        }

        @JavascriptInterface
        fun ocrPaddleFullImageBase64(base64Str: String, preferLatin: Boolean, callbackId: String) {
            Thread {
                val respStr = try {
                    NativePaddleOcrHelper.recognizeFullImage(this@MainActivity, base64Str, preferLatin).toString()
                } catch (e: Throwable) {
                    JSONObject().apply {
                        put("ok", false)
                        put("fallback", true)
                        put("error", e.message ?: "PaddleOCR tam sayfa hata")
                    }.toString()
                }
                runOnUiThread {
                    val qId = JSONObject.quote(callbackId)
                    val qJson = JSONObject.quote(respStr)
                    webView.evaluateJavascript("if(window.__nativePaddleCallback) window.__nativePaddleCallback($qId, $qJson);", null)
                }
            }.start()
        }

        @JavascriptInterface
        fun wipeAllData() {
            RksDataStore.wipeAll(this@MainActivity)
            AlarmScheduler.cancelAll(this@MainActivity)
            BadgeHelper.clearAllNotificationsAndBadge(this@MainActivity)
            RksWidgetProvider.refreshAllWidgets(this@MainActivity)
            runOnUiThread {
                try {
                    WebStorage.getInstance().deleteAllData()
                    CookieManager.getInstance().removeAllCookies(null)
                    webView.clearCache(true)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun saveBase64File(filename: String, mimeType: String, base64Data: String, shareAfter: Boolean) {
            try {
                val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                val safeName = filename.replace(Regex("[^A-Za-z0-9._\\-ğüşöçıİĞÜŞÖÇ ]"), "_")
                val effMime = mimeType.ifBlank { "application/octet-stream" }
                val isAudioFile = effMime.startsWith("audio/", ignoreCase = true) ||
                    safeName.endsWith(".wav", ignoreCase = true) ||
                    safeName.endsWith(".mp3", ignoreCase = true) ||
                    safeName.endsWith(".m4a", ignoreCase = true) ||
                    safeName.endsWith(".ogg", ignoreCase = true)
                val subFolder = if (isAudioFile) "ElTerminali/Sesler" else "ElTerminali"
                if (isAudioFile) ensureMinimalAudioCoverInSeslerFolder()

                var savedUri: Uri? = null
                val displayPath = "İndirilenler/$subFolder/$safeName"

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val cv = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.MIME_TYPE, effMime)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + subFolder)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        savedUri = uri
                        if (shareAfter) shareUris(listOf(uri), effMime, safeName, "")
                    }
                } else {
                    val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), subFolder).apply { mkdirs() }
                    val f = File(dir, safeName)
                    FileOutputStream(f).use { it.write(bytes) }
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", f)
                    savedUri = uri
                    if (shareAfter) shareUris(listOf(uri), effMime, safeName, "")
                }

                if (savedUri != null) {
                    val info = JSONObject().apply {
                        put("ok", true)
                        put("fileName", safeName)
                        put("displayPath", displayPath)
                        put("uriStr", savedUri.toString())
                        put("mimeType", effMime)
                    }.toString()
                    runOnUiThread {
                        val qInfo = JSONObject.quote(info)
                        webView.evaluateJavascript("if(window.__onNativeFileSaved) window.__onNativeFileSaved($qInfo);", null)
                    }
                }
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun openSavedFile(uriStr: String, mimeType: String) {
            runOnUiThread {
                val uri = try { Uri.parse(uriStr) } catch (_: Exception) { null }
                if (uri == null) { openDownloadsFolder(); return@runOnUiThread }
                try {
                    val i = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, mimeType.ifBlank { "*/*" })
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(i, "Dosyayı Aç"))
                    return@runOnUiThread
                } catch (_: Exception) {}
                try {
                    val i2 = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "*/*")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(i2, "Dosyayı Aç"))
                } catch (_: Exception) {
                    openDownloadsFolder()
                }
            }
        }

        @JavascriptInterface
        fun shareExcelViaMail(toEmail: String, subject: String, bodyTxt: String, fileName: String, xmlContent: String) {
            try {
                val f = safeCacheFile(fileName, "rapor.xls")
                f.writeText(xmlContent, Charsets.UTF_8)
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", f)
                shareMailWithUris(toEmail, subject, bodyTxt, arrayListOf(uri))
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun shareImhaMailWithFiles(toEmail: String, subject: String, bodyTxt: String, filesJson: String) {
            try {
                val arr = JSONArray(filesJson)
                val uris = ArrayList<Uri>()
                val limit = minOf(arr.length(), 15)
                for (i in 0 until limit) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("name", "ek_${i + 1}")
                    val b64 = o.optString("base64", "")
                    if (b64.isBlank()) continue
                    val f = safeCacheFile(name, "ek_${i + 1}.bin")
                    FileOutputStream(f).use { it.write(Base64.decode(b64, Base64.DEFAULT)) }
                    uris.add(FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", f))
                }
                if (uris.isNotEmpty()) shareMailWithUris(toEmail, subject, bodyTxt, uris)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun shareEt2File(fileName: String, content: String, summary: String) {
            try {
                val f = safeCacheFile(fileName, "paket.et2")
                f.writeText(content, Charsets.UTF_8)
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", f)
                shareUris(listOf(uri), "text/plain", f.name, summary)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun playSystemSound(key: String) {
            val mode = RksDataStore.getAlertMode(this@MainActivity)
            if (mode == "silent") return
            if (mode == "vibrate" && (key.startsWith("alarm") || key.startsWith("bildirim"))) return
            val rawId = when (key) {
                "barkod" -> R.raw.barkod
                "kaydet" -> R.raw.kaydet
                "hata" -> R.raw.hata
                "alarm-acil" -> R.raw.alarm_acil
                "alarm-klasik" -> R.raw.alarm_klasik
                "bildirim-ciftnote" -> R.raw.bildirim_ciftnote
                else -> R.raw.bildirim_yumusak
            }
            runOnUiThread {
                try {
                    val mp = MediaPlayer.create(this@MainActivity, rawId)
                    mp?.setOnCompletionListener { it.release() }
                    mp?.start()
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun saveIntegrityHash(key: String, hash: String) = RksDataStore.saveIntegrityHash(this@MainActivity, key, hash)

        @JavascriptInterface
        fun getIntegrityHash(key: String): String = RksDataStore.getIntegrityHash(this@MainActivity, key)

        @JavascriptInterface
        fun getNotificationPermissionStatus(): String {
            return if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            ) "granted" else "default"
        }

        @JavascriptInterface
        fun requestAllStartupPermissions() {
            runOnUiThread { requestStartupRuntimePermissions() }
        }

        @JavascriptInterface
        fun requestCameraPermission() {
            runOnUiThread {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    permReqStartedMs = System.currentTimeMillis()
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.CAMERA), 101)
                } else {
                    Toast.makeText(this@MainActivity, "Kamera izni zaten açık ✓", Toast.LENGTH_SHORT).show()
                    notifyWebPermissionsChanged()
                }
            }
        }

        @JavascriptInterface
        fun requestNotificationPermission() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runOnUiThread {
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        permReqStartedMs = System.currentTimeMillis()
                        ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 102)
                    } else {
                        Toast.makeText(this@MainActivity, "Bildirim izni zaten açık ✓", Toast.LENGTH_SHORT).show()
                        notifyWebPermissionsChanged()
                    }
                }
            } else {
                openNotificationSettings()
            }
        }

        @JavascriptInterface
        fun requestExactAlarmPermission() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runOnUiThread {
                    try {
                        startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
                    } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        @SuppressLint("BatteryLife")
        fun requestIgnoreBatteryOpt() {
            runOnUiThread {
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                    openNotificationSettings()
                }
            }
        }

        @JavascriptInterface
        fun openNotificationSettings() {
            runOnUiThread {
                try {
                    val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    }
                    startActivity(i)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun openLockScreenNotifSettings() = openNotificationSettings()

        @JavascriptInterface
        fun getPermissionChecklistJson(): String {
            val camOk = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            val micOk = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val notifOk = getNotificationPermissionStatus() == "granted"
            val exactOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
            } else true
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val batOk = pm.isIgnoringBatteryOptimizations(packageName)
            val instOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) packageManager.canRequestPackageInstalls() else true
            return JSONObject().apply {
                put("camera", camOk)
                put("mic", micOk)
                put("notif", notifOk)
                put("exactAlarm", exactOk)
                put("batteryOpt", batOk)
                put("installUnknown", instOk)
                put("badgeEnabled", RksDataStore.isBadgeEnabled(this@MainActivity))
                put("lockBarEnabled", RksDataStore.isLockBarEnabled(this@MainActivity))
                put("serverOffsetMs", RksDataStore.getServerTimeOffset(this@MainActivity))
            }.toString()
        }

        private fun shareMailWithUris(toEmail: String, subject: String, bodyTxt: String, uris: ArrayList<Uri>) {
            runOnUiThread {
                try {
                    val i = Intent(if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).apply {
                        type = "*/*"
                        if (toEmail.isNotBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(toEmail))
                        putExtra(Intent.EXTRA_SUBJECT, subject)
                        putExtra(Intent.EXTRA_TEXT, bodyTxt)
                        if (uris.size > 1) putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                        else if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0])
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(i, "Raporu Gönder"))
                } catch (_: Exception) {}
            }
        }

        private fun shareUris(uris: List<Uri>, mimeType: String, title: String, text: String) {
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_SEND).apply {
                        type = mimeType.ifBlank { "*/*" }
                        putExtra(Intent.EXTRA_SUBJECT, title)
                        if (text.isNotBlank()) putExtra(Intent.EXTRA_TEXT, text)
                        putExtra(Intent.EXTRA_STREAM, uris[0])
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(i, "Paylaş"))
                } catch (_: Exception) {}
            }
        }
    }
}
