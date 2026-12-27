package com.elterminali.v2

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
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
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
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
    private var torchOn = false
    private val delivered = AtomicBoolean(false)
    private val ocrBusy = AtomicBoolean(false)

    @Volatile private var lastOcrMs: Long = 0L
    @Volatile private var lastOcrPrimary: String = ""
    @Volatile private var ocrStableHits: Int = 0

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
        // Yalnızca sayısal ağırlıklı satırlarda harf->rakam düzeltmesi uygula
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

    private fun extractScreenCandidates(rawText: String): List<String> {
        if (rawText.isBlank()) return emptyList()
        val found = LinkedHashSet<String>()

        // 1) SKU kodları (MRK.04785, YS3525 vb.)
        Regex("\\b(MRK\\.?\\d{4,6}|YS\\d{3,6})\\b", RegexOption.IGNORE_CASE).findAll(rawText).forEach {
            found.add(it.value.uppercase())
        }

        // 2) Satır bazlı el terminali ekran barkod / sayı çıkarımı
        for (rawLine in rawText.lines()) {
            val line = normalizeNumericLine(rawLine)
            // Doğrudan 6-22 haneli sayı blokları
            Regex("\\d{6,22}").findAll(line).forEach { m ->
                val v = m.value
                // Saat/tarih benzeri 6-8 hane elemek için noktalı tarih satırı kontrolü
                if (!(v.length <= 8 && rawLine.contains(".") && rawLine.contains(":"))) {
                    found.add(v)
                }
            }
            // Boşluk veya tire ile bölünmüş barkod satırı (ör: 869 0504 420712 veya 8 690504 420712)
            val onlyDigits = line.replace(Regex("[^0-9]"), "")
            val nonDigitRatio = if (line.isNotEmpty()) (line.length - onlyDigits.length).toFloat() / line.length else 1f
            if (onlyDigits.length in 7..20 && nonDigitRatio < 0.45f) {
                found.add(onlyDigits)
            }
        }

        // 3) En kaliteli adayları öne sırala: Geçerli GTIN -> 13/14/8 hane -> SKU -> uzun sayı -> 6+ hane
        return found.sortedByDescending { c ->
            when {
                isValidEanChecksum(c) -> 100
                c.all { it.isDigit() } && (c.length == 13 || c.length == 14) -> 85
                c.startsWith("MRK") || c.startsWith("YS") -> 75
                c.all { it.isDigit() } && c.length == 8 -> 70
                c.all { it.isDigit() } && c.length >= 10 -> 60
                else -> 40 + c.length.coerceAtMost(15)
            }
        }.take(10)
    }

    private fun deliverResult(primaryCode: String, allCandidates: List<String>) {
        if (delivered.compareAndSet(false, true)) {
            runOnUiThread {
                val arr = JSONArray()
                allCandidates.forEach { arr.put(it) }
                val resIntent = Intent().apply {
                    putExtra("scanned_code", primaryCode)
                    putExtra("scanned_candidates_json", arr.toString())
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
            val barcodeScanner = BarcodeScanning.getClient(bcOptions)
            val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(1280, 720))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                val mediaImg = imageProxy.image
                if (mediaImg == null || delivered.get()) {
                    imageProxy.close()
                    return@setAnalyzer
                }
                val img = InputImage.fromMediaImage(mediaImg, imageProxy.imageInfo.rotationDegrees)
                barcodeScanner.process(img)
                    .addOnSuccessListener { barcodes ->
                        val allBc = barcodes.mapNotNull { it.rawValue?.trim()?.takeIf { s -> s.isNotEmpty() } }.distinct()
                        if (allBc.isNotEmpty()) {
                            deliverResult(allBc.first(), allBc)
                            imageProxy.close()
                            return@addOnSuccessListener
                        }
                        // Barkod çizgisi okunamadıysa otomatik olarak El Terminali ekranındaki sayı/SKU'ları oku
                        val now = System.currentTimeMillis()
                        if (now - lastOcrMs >= 240L && ocrBusy.compareAndSet(false, true)) {
                            lastOcrMs = now
                            textRecognizer.process(img)
                                .addOnSuccessListener { vt ->
                                    val cands = extractScreenCandidates(vt.text)
                                    if (cands.isNotEmpty()) {
                                        val primary = cands.first()
                                        if (isValidEanChecksum(primary)) {
                                            deliverResult(primary, cands)
                                        } else if (primary == lastOcrPrimary || cands.contains(lastOcrPrimary)) {
                                            ocrStableHits++
                                            if (ocrStableHits >= 2) {
                                                deliverResult(primary, cands)
                                            }
                                        } else {
                                            lastOcrPrimary = primary
                                            ocrStableHits = 1
                                            runOnUiThread {
                                                tvHint.text = "Ekran okundu: $primary (doğrulanıyor...)"
                                            }
                                        }
                                    }
                                }
                                .addOnCompleteListener {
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
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}
