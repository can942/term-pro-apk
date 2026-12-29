package com.elterminali.v2

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.Image
import android.os.Bundle
import android.util.Size
import android.view.MotionEvent
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class NativeScannerActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var tvHint: TextView
    private lateinit var cameraExecutor: ExecutorService
    private var camera: Camera? = null
    private var barcodeScannerClient: BarcodeScanner? = null
    private var textRecognizerClient: TextRecognizer? = null
    private var torchOn = false
    private val delivered = AtomicBoolean(false)
    private val ocrBusy = AtomicBoolean(false)

    @Volatile private var lastOcrMs: Long = 0L
    @Volatile private var ocrFrameTick: Int = 0
    @Volatile private var lastOcrPrimary: String = ""
    @Volatile private var ocrStableHits: Int = 0
    @Volatile private var zebraNameFrames: Int = 0

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scanner)
        previewView = findViewById(R.id.previewView)
        tvHint = findViewById(R.id.tvScanHint)
        cameraExecutor = Executors.newSingleThreadExecutor()

        findViewById<Button>(R.id.btnScanClose).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnScanTorch).setOnClickListener {
            torchOn = !torchOn
            camera?.cameraControl?.enableTorch(torchOn)
        }
        findViewById<SeekBar>(R.id.seekScanZoom).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                camera?.cameraControl?.setLinearZoom((progress / 100f).coerceIn(0f, 1f))
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        previewView.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_UP) {
                val pt = previewView.meteringPointFactory.createPoint(ev.x, ev.y)
                val action = FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                    .setAutoCancelDuration(3, TimeUnit.SECONDS)
                    .build()
                camera?.cameraControl?.startFocusAndMetering(action)
            }
            true
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 401)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 401 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            Toast.makeText(this, "Barkod okutmak için kamera izni gerekli", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun isPhoneLike(digits: String): Boolean {
        if (digits.startsWith("0850") || digits.startsWith("0800") || digits.startsWith("444")) return true
        if (digits.length == 11 && (digits.startsWith("05") || digits.startsWith("02") || digits.startsWith("03") || digits.startsWith("04"))) return true
        if (digits.length == 10 && digits.startsWith("5")) return true
        return false
    }

    private fun isValidEanChecksum(code: String): Boolean {
        if (code.length != 8 && code.length != 13 && code.length != 14) return false
        if (!code.all { it.isDigit() }) return false
        val check = code.last() - '0'
        var sum = 0
        val body = code.dropLast(1)
        for (i in body.indices) {
            val d = body[body.length - 1 - i] - '0'
            sum += if (i % 2 == 0) d * 3 else d
        }
        val expected = (10 - (sum % 10)) % 10
        return expected == check
    }

    private fun normalizeNumericLine(line: String): String {
        val trimmed = line.trim()
        val digitCount = trimmed.count { it.isDigit() }
        if (digitCount < 4) return trimmed
        val sb = StringBuilder(trimmed.length)
        for (ch in trimmed) {
            sb.append(
                when (ch) {
                    'O', 'o', 'D', 'Q' -> '0'
                    'I', 'l', '|', '!' -> '1'
                    'S', 's' -> '5'
                    'B' -> '8'
                    'Z', 'z' -> '2'
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    private fun addDigitCandidates(rawDigits: String, found: LinkedHashSet<String>) {
        val d = rawDigits.trim()
        if (d.length < 6 || isPhoneLike(d)) return
        found.add(d)
        if (d.length == 14 && d.startsWith("0")) {
            val e13 = d.substring(1)
            if (!isPhoneLike(e13)) found.add(e13)
        }
        if (d.length > 13) {
            for (win in intArrayOf(14, 13)) {
                if (d.length < win) continue
                for (s in 0..(d.length - win)) {
                    val sub = d.substring(s, s + win)
                    if (!isPhoneLike(sub) && isValidEanChecksum(sub)) {
                        found.add(sub)
                        if (win == 14 && sub.startsWith("0")) found.add(sub.substring(1))
                    }
                }
            }
        }
    }

    private fun extractScreenCandidates(rawText: String): List<String> {
        if (rawText.isBlank()) return emptyList()
        val found = LinkedHashSet<String>()

        Regex("\\b(MRK\\.?\\d{4,6}|YS\\d{3,6})\\b", RegexOption.IGNORE_CASE).findAll(rawText).forEach {
            found.add(it.value.uppercase())
        }

        val rawLines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val normLines = rawLines.map { normalizeNumericLine(it) }

        for (i in normLines.indices) {
            val line = normLines[i]
            val orig = rawLines[i]
            Regex("\\d{6,22}").findAll(line).forEach { m ->
                val v = m.value
                if (!(v.length <= 8 && orig.contains(".") && orig.contains(":"))) {
                    addDigitCandidates(v, found)
                }
            }
            val onlyDigits = line.replace(Regex("[^0-9]"), "")
            val nonDigitRatio = if (line.isNotEmpty()) (line.length - onlyDigits.length).toFloat() / line.length else 1f
            if (onlyDigits.length in 7..22 && nonDigitRatio < 0.52f) {
                addDigitCandidates(onlyDigits, found)
            }
            if (i + 1 < normLines.size) {
                val d1 = onlyDigits
                val d2 = normLines[i + 1].replace(Regex("[^0-9]"), "")
                if (d1.isNotEmpty() && d2.isNotEmpty() && (d1.length + d2.length) in 8..16) {
                    val joined = d1 + d2
                    if (isValidEanChecksum(joined) || (joined.length == 14 && joined.startsWith("0") && isValidEanChecksum(joined.substring(1)))) {
                        addDigitCandidates(joined, found)
                    }
                }
            }
        }

        return found.sortedByDescending { c ->
            when {
                isValidEanChecksum(c) && (c.length == 13 || c.length == 14) -> 120
                isValidEanChecksum(c) && c.length == 8 -> 105
                c.all { it.isDigit() } && (c.length == 13 || c.length == 14) && (c.startsWith("86") || c.startsWith("086")) -> 95
                c.all { it.isDigit() } && (c.length == 13 || c.length == 14) -> 85
                c.startsWith("MRK") || c.startsWith("YS") -> 75
                c.all { it.isDigit() } && c.length >= 8 -> 65
                else -> 40 + c.length.coerceAtMost(15)
            }
        }.take(12)
    }

    // Koyu Zebra ekranındaki düşük kontrastlı gri rakamları (#888 üstü #2b3033) net siyah-beyaz metne çevirir!
    private fun buildEnhancedCenterGrayBitmap(mediaImg: Image): Bitmap? {
        return try {
            val w = mediaImg.width
            val h = mediaImg.height
            val yPlane = mediaImg.planes[0]
            val buf = yPlane.buffer
            val rowStride = yPlane.rowStride
            val pixelStride = yPlane.pixelStride

            val x0 = (w * 0.10f).toInt()
            val y0 = (h * 0.10f).toInt()
            val cw = ((w * 0.80f).toInt()).coerceAtLeast(64)
            val ch = ((h * 0.80f).toInt()).coerceAtLeast(64)
            val step = if (cw > 1100 || ch > 1100) 2 else 1
            val outW = (cw / step).coerceAtLeast(32)
            val outH = (ch / step).coerceAtLeast(32)

            val lum = IntArray(outW * outH)
            var sum = 0L
            var minV = 255
            var maxV = 0
            var idx = 0
            for (ry in 0 until outH) {
                val sy = (y0 + ry * step).coerceAtMost(h - 1)
                val rowOff = sy * rowStride
                for (rx in 0 until outW) {
                    val sx = (x0 + rx * step).coerceAtMost(w - 1)
                    val pos = rowOff + sx * pixelStride
                    val v = if (pos >= 0 && pos < buf.limit()) (buf.get(pos).toInt() and 0xFF) else 128
                    lum[idx++] = v
                    sum += v
                    if (v < minV) minV = v
                    if (v > maxV) maxV = v
                }
            }
            val mean = (sum / lum.size.coerceAtLeast(1)).toInt()
            val span = (maxV - minV).coerceAtLeast(24)
            val invertForDarkScreen = mean < 142

            val pixels = IntArray(lum.size)
            for (i in lum.indices) {
                var norm = ((lum[i] - minV) * 255) / span
                if (invertForDarkScreen) norm = 255 - norm
                // Güçlü kontrast genişletme (Zebra gri rakamlarını simsiyah yapar)
                var enhanced = ((norm - 128) * 18) / 10 + 128
                if (enhanced < 0) enhanced = 0 else if (enhanced > 255) enhanced = 255
                pixels[i] = Color.rgb(enhanced, enhanced, enhanced)
            }
            Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            null
        }
    }

    private fun looksLikeZebraProductScreen(rawText: String): Boolean {
        val low = rawText.lowercase()
        val hasUiCue = low.contains("ürün sayısı") || low.contains("urun sayisi") ||
            low.contains("parça ekle") || low.contains("parca ekle") ||
            Regex("\\b[a-z]\\d{2}-\\d{2}-[a-z]\\d{2}\\b", RegexOption.IGNORE_CASE).containsMatchIn(rawText)
        val hasWeight = Regex("\\b\\d+\\s*(g|gr|ml|kg|l|lt|adet)\\b", RegexOption.IGNORE_CASE).containsMatchIn(rawText)
        return hasUiCue && hasWeight && rawText.length >= 28
    }

    private fun deliverResult(primaryCode: String, allCandidates: List<String>, rawOcrText: String) {
        if (delivered.compareAndSet(false, true)) {
            runOnUiThread {
                val arr = JSONArray()
                allCandidates.forEach { arr.put(it) }
                val resIntent = Intent().apply {
                    putExtra("scanned_code", primaryCode)
                    putExtra("scanned_candidates_json", arr.toString())
                    putExtra("scanned_ocr_text", rawOcrText.take(700))
                }
                setResult(RESULT_OK, resIntent)
                finish()
            }
        }
    }

    @Suppress("DEPRECATION")
    @OptIn(ExperimentalGetImage::class)
    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val bcOptions = BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS)
                .build()
            try { barcodeScannerClient?.close() } catch (_: Exception) {}
            try { textRecognizerClient?.close() } catch (_: Exception) {}
            val barcodeScanner = BarcodeScanning.getClient(bcOptions).also { barcodeScannerClient = it }
            val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { textRecognizerClient = it }

            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(1920, 1080))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                val mediaImg = imageProxy.image
                if (mediaImg == null || delivered.get()) {
                    imageProxy.close()
                    return@setAnalyzer
                }
                val rot = imageProxy.imageInfo.rotationDegrees
                val img = InputImage.fromMediaImage(mediaImg, rot)
                barcodeScanner.process(img)
                    .addOnSuccessListener { barcodes ->
                        val allBc = barcodes.mapNotNull { it.rawValue?.trim()?.takeIf { s -> s.isNotEmpty() } }.distinct()
                        if (allBc.isNotEmpty()) {
                            deliverResult(allBc.first(), allBc, "")
                            imageProxy.close()
                            return@addOnSuccessListener
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastOcrMs >= 200L && ocrBusy.compareAndSet(false, true)) {
                            lastOcrMs = now
                            val tick = ocrFrameTick++
                            // Çift karelerde normal, tek karelerde koyu Zebra ekranı için kontrast+ters çevrilmiş merkez kare!
                            val enhancedBmp = if (tick % 2 == 1) buildEnhancedCenterGrayBitmap(mediaImg) else null
                            val ocrInput = if (enhancedBmp != null) InputImage.fromBitmap(enhancedBmp, rot) else img
                            textRecognizer.process(ocrInput)
                                .addOnSuccessListener { vt ->
                                    val fullTxt = vt.text ?: ""
                                    val cands = extractScreenCandidates(fullTxt)
                                    if (cands.isNotEmpty()) {
                                        zebraNameFrames = 0
                                        val primary = cands.first()
                                        if (isValidEanChecksum(primary) || (primary.length == 14 && primary.startsWith("0") && isValidEanChecksum(primary.substring(1)))) {
                                            deliverResult(primary, cands, fullTxt)
                                        } else if (primary == lastOcrPrimary || cands.contains(lastOcrPrimary)) {
                                            ocrStableHits++
                                            if (ocrStableHits >= 2) {
                                                deliverResult(primary, cands, fullTxt)
                                            }
                                        } else {
                                            lastOcrPrimary = primary
                                            ocrStableHits = 1
                                            runOnUiThread { tvHint.text = "Okundu: $primary (doğrulanıyor...)" }
                                        }
                                    } else if (looksLikeZebraProductScreen(fullTxt)) {
                                        zebraNameFrames++
                                        runOnUiThread { tvHint.text = "Zebra ekranı algılandı, ürün okunuyor..." }
                                        if (zebraNameFrames >= 3) {
                                            deliverResult("__OCR_NAME__", emptyList(), fullTxt)
                                        }
                                    }
                                }
                                .addOnCompleteListener {
                                    try { enhancedBmp?.recycle() } catch (_: Exception) {}
                                    ocrBusy.set(false)
                                    imageProxy.close()
                                }
                        } else {
                            imageProxy.close()
                        }
                    }
                    .addOnFailureListener {
                        imageProxy.close()
                    }
            }

            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Toast.makeText(this, "Kamera başlatılamadı", Toast.LENGTH_SHORT).show()
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        try { barcodeScannerClient?.close(); barcodeScannerClient = null } catch (_: Exception) {}
        try { textRecognizerClient?.close(); textRecognizerClient = null } catch (_: Exception) {}
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}
