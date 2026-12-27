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
    private val forceOcrNow = AtomicBoolean(false)

    @Volatile private var lastOcrMs: Long = 0L
    @Volatile private var lastOcrCandidate: String = ""
    @Volatile private var ocrHits: Int = 0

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
        findViewById<Button>(R.id.btnScanOcrNow).setOnClickListener {
            forceOcrNow.set(true)
            tvHint.text = "El terminali ekranı okunuyor..."
        }
        findViewById<SeekBar>(R.id.seekScanZoom).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                camera?.cameraControl?.setLinearZoom((progress / 100f).coerceIn(0f, 1f))
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // Ekrana dokunarak anlık odaklama (parlak el terminali ekranı için kritik!)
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

    private fun extractScreenCodeCandidate(rawText: String): String? {
        if (rawText.isBlank()) return null
        val cleaned = rawText
            .replace('O', '0').replace('o', '0')
            .replace('I', '1').replace('l', '1')
            .replace('|', '1')

        // 1) 8-18 haneli barkod (EAN-8, EAN-13, GTIN-14, dahili barkod)
        val digitMatches = Regex("\\b\\d{8,18}\\b").findAll(cleaned).map { it.value }.toList()
        val eanPreferred = digitMatches.firstOrNull { it.length == 13 || it.length == 14 || it.length == 8 }
        if (eanPreferred != null) return eanPreferred
        if (digitMatches.isNotEmpty()) return digitMatches.first()

        // 2) Boşluklu veya tireli uzun barkod dizisi (el terminali ekranında bölünmüş 869 0504 ... gibi)
        val lines = rawText.lines()
        for (ln in lines) {
            val digitsOnly = ln.replace(Regex("[^0-9]"), "")
            if (digitsOnly.length in 12..14 && ln.length <= 24) {
                return digitsOnly
            }
        }

        // 3) SKU formatları (MRK.04785, YS3525 vb.)
        val skuMatch = Regex("\\b(MRK\\.?\\d{4,6}|YS\\d{3,6})\\b", RegexOption.IGNORE_CASE).find(rawText)
        if (skuMatch != null) return skuMatch.value.uppercase()

        return null
    }

    private fun deliverResult(code: String) {
        if (delivered.compareAndSet(false, true)) {
            runOnUiThread {
                setResult(RESULT_OK, Intent().putExtra("scanned_code", code))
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
                        val raw = barcodes.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue?.trim()
                        if (!raw.isNullOrBlank()) {
                            deliverResult(raw)
                            imageProxy.close()
                            return@addOnSuccessListener
                        }
                        // Barkod bulunamadıysa el terminali ekranı / rakamlar için ML Kit OCR çalıştır
                        val now = System.currentTimeMillis()
                        val forced = forceOcrNow.getAndSet(false)
                        if ((forced || now - lastOcrMs >= 380L) && ocrBusy.compareAndSet(false, true)) {
                            lastOcrMs = now
                            textRecognizer.process(img)
                                .addOnSuccessListener { vt ->
                                    val cand = extractScreenCodeCandidate(vt.text)
                                    if (!cand.isNullOrBlank()) {
                                        if (forced) {
                                            deliverResult(cand)
                                        } else if (cand == lastOcrCandidate) {
                                            ocrHits++
                                            if (ocrHits >= 2) deliverResult(cand)
                                        } else {
                                            lastOcrCandidate = cand
                                            ocrHits = 1
                                            runOnUiThread { tvHint.text = "Ekran okundu: $cand (doğrulanıyor...)" }
                                        }
                                    } else if (forced) {
                                        runOnUiThread { tvHint.text = "Ekranda kod bulunamadı — yaklaştırıp tekrar dene" }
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
