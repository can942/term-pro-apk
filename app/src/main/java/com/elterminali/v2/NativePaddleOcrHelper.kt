package com.elterminali.v2

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import java.util.Collections
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object NativePaddleOcrHelper {

    private const val ASSET_DIR = "paddleocr"
    private const val LOCAL_DIR = "paddleocr_v85"

    private var env: OrtEnvironment? = null
    private var detSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private var recLatinSession: OrtSession? = null

    private var detInputName: String = "x"
    private var recInputName: String = "x"
    private var recHeight: Int = 48
    private var recDict: List<String> = emptyList()

    private var hasLatinModel: Boolean = false
    private var recLatinInputName: String = "x"
    private var recLatinHeight: Int = 48
    private var recLatinDict: List<String> = emptyList()

    private var initialized: Boolean = false
    private var initFailed: Boolean = false

    private data class RecResult(val text: String, val conf: Int)
    private data class DetBox(val x0: Int, val y0: Int, val x1: Int, val y1: Int, val score: Float)

    private fun copyAssetIfNeeded(ctx: Context, assetName: String, dstFile: File): Boolean {
        if (dstFile.exists() && dstFile.length() > 1024L) return true
        return try {
            ctx.applicationContext.assets.open("$ASSET_DIR/$assetName").use { inp ->
                FileOutputStream(dstFile).use { out ->
                    val buf = ByteArray(32768)
                    while (true) {
                        val r = inp.read(buf)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                    }
                    out.flush()
                }
            }
            dstFile.exists() && dstFile.length() > 1024L
        } catch (_: Throwable) {
            false
        }
    }

    private fun loadDictFromAsset(ctx: Context, assetName: String): List<String> {
        return try {
            ctx.applicationContext.assets.open("$ASSET_DIR/$assetName").bufferedReader(Charsets.UTF_8).use { br ->
                br.readLines()
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    @Synchronized
    private fun ensureInitialized(ctx: Context): Boolean {
        if (initialized) return true
        if (initFailed) return false
        return try {
            val manifestStr = ctx.applicationContext.assets.open("$ASSET_DIR/manifest.json")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            val mf = JSONObject(manifestStr)
            val detFile = mf.optString("detFile", "det.onnx")
            val recFile = mf.optString("recFile", "rec.onnx")
            val dictFile = mf.optString("dictFile", "dict.txt")

            detInputName = mf.optString("detInputName", "x").ifBlank { "x" }
            recInputName = mf.optString("recInputName", "x").ifBlank { "x" }
            recHeight = mf.optInt("recHeight", 48).coerceIn(32, 64)

            val baseDir = File(ctx.applicationContext.filesDir, LOCAL_DIR)
            if (!baseDir.exists()) baseDir.mkdirs()

            val detLocal = File(baseDir, detFile)
            val recLocal = File(baseDir, recFile)
            if (!copyAssetIfNeeded(ctx, detFile, detLocal) || !copyAssetIfNeeded(ctx, recFile, recLocal)) {
                initFailed = true
                return false
            }

            recDict = loadDictFromAsset(ctx, dictFile)
            if (recDict.isEmpty()) {
                initFailed = true
                return false
            }

            val ortEnv = OrtEnvironment.getEnvironment()
            env = ortEnv
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            }
            detSession = ortEnv.createSession(detLocal.absolutePath, opts)
            recSession = ortEnv.createSession(recLocal.absolutePath, opts)

            // Optional native Turkish/Latin rec model
            if (mf.optBoolean("hasLatin", false)) {
                val latFile = mf.optString("recLatinFile", "")
                val latDictFile = mf.optString("dictLatinFile", "")
                if (latFile.isNotBlank() && latDictFile.isNotBlank()) {
                    val latLocal = File(baseDir, latFile)
                    if (copyAssetIfNeeded(ctx, latFile, latLocal)) {
                        val lDict = loadDictFromAsset(ctx, latDictFile)
                        if (lDict.isNotEmpty()) {
                            recLatinSession = ortEnv.createSession(latLocal.absolutePath, opts)
                            recLatinDict = lDict
                            recLatinInputName = mf.optString("recLatinInputName", "x").ifBlank { "x" }
                            recLatinHeight = mf.optInt("recLatinHeight", 48).coerceIn(32, 64)
                            hasLatinModel = true
                        }
                    }
                }
            }
            try { opts.close() } catch (_: Exception) {}
            initialized = true
            true
        } catch (_: Throwable) {
            initFailed = true
            release()
            false
        }
    }

    @Synchronized
    fun hasLatinSupport(ctx: Context): Boolean {
        return ensureInitialized(ctx) && hasLatinModel
    }

    private fun isAllowedLatinChar(ch: String): Boolean {
        if (ch.length != 1) return false
        val c = ch[0]
        if (c == ' ') return true
        if (c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z') return true
        if (c in "çÇğĞıİöÖşŞüÜâÂîÎûÛ.,:;!?/-+%()[]'\"@#&*=_") return true
        return false
    }

    private fun buildAllowedMask(dict: List<String>, numClasses: Int, whitelist: String): BooleanArray? {
        if (whitelist.isBlank()) return null
        val mask = BooleanArray(numClasses)
        mask[0] = true // CTC blank always allowed
        val spaceIdx = if (numClasses == dict.size + 2) dict.size + 1 else -1
        if (whitelist == "__LATIN__") {
            for (i in dict.indices) {
                val cls = i + 1
                if (cls < numClasses && isAllowedLatinChar(dict[i])) {
                    mask[cls] = true
                }
            }
            if (spaceIdx in 1 until numClasses) mask[spaceIdx] = true
            return mask
        }
        val allowSet = HashSet<Char>(whitelist.length * 2)
        for (c in whitelist) allowSet.add(c)
        var anyHit = false
        for (i in dict.indices) {
            val s = dict[i]
            val cls = i + 1
            if (cls < numClasses && s.length == 1 && allowSet.contains(s[0])) {
                mask[cls] = true
                anyHit = true
            }
        }
        if (spaceIdx in 1 until numClasses && allowSet.contains(' ')) {
            mask[spaceIdx] = true
        }
        return if (anyHit) mask else null
    }

    private fun runRecOnBitmap(
        srcBmp: Bitmap,
        whitelist: String,
        useLatin: Boolean
    ): RecResult {
        val ortEnv = env ?: return RecResult("", 0)
        val sess = if (useLatin && hasLatinModel && recLatinSession != null) recLatinSession!! else (recSession ?: return RecResult("", 0))
        val dict = if (useLatin && hasLatinModel && recLatinDict.isNotEmpty()) recLatinDict else recDict
        val inName = if (useLatin && hasLatinModel && recLatinSession != null) recLatinInputName else recInputName
        val targetH = if (useLatin && hasLatinModel && recLatinSession != null) recLatinHeight else recHeight

        // Add subtle white padding so characters touching edges aren't clipped
        val pad = 4
        val paddedW = srcBmp.width + pad * 2
        val paddedH = srcBmp.height + pad * 2
        val ratio = paddedW.toFloat() / max(1, paddedH).toFloat()
        val resizedW = max(12, min(960, (targetH * ratio).roundToInt()))
        val tensorW = max(48, (ceil(resizedW / 8.0) * 8.0).toInt())

        var paddedBmp: Bitmap? = null
        var scaledBmp: Bitmap? = null
        try {
            paddedBmp = Bitmap.createBitmap(paddedW, paddedH, Bitmap.Config.ARGB_8888)
            val pCanvas = Canvas(paddedBmp)
            pCanvas.drawColor(Color.WHITE)
            pCanvas.drawBitmap(srcBmp, pad.toFloat(), pad.toFloat(), null)

            scaledBmp = Bitmap.createScaledBitmap(paddedBmp, resizedW, targetH, true)
            val pixels = IntArray(resizedW * targetH)
            scaledBmp.getPixels(pixels, 0, resizedW, 0, 0, resizedW, targetH)

            val plane = targetH * tensorW
            val data = FloatArray(3 * plane)
            // Right-padding defaults to 0.0f (neutral in [-1, 1] normalization)
            for (y in 0 until targetH) {
                val srcRow = y * resizedW
                val dstRow = y * tensorW
                for (x in 0 until resizedW) {
                    val px = pixels[srcRow + x]
                    val r = ((px shr 16) and 0xFF) / 255.0f
                    val g = ((px shr 8) and 0xFF) / 255.0f
                    val b = (px and 0xFF) / 255.0f
                    // PaddleOCR BGR channel order, normalized (v - 0.5) / 0.5
                    data[dstRow + x] = (b - 0.5f) * 2.0f
                    data[plane + dstRow + x] = (g - 0.5f) * 2.0f
                    data[2 * plane + dstRow + x] = (r - 0.5f) * 2.0f
                }
            }

            OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(data), longArrayOf(1L, 3L, targetH.toLong(), tensorW.toLong())).use { tensor ->
                sess.run(Collections.singletonMap(inName, tensor)).use { result ->
                    val outTensor = result.get(0) as OnnxTensor
                    val shape = outTensor.info.shape
                    if (shape.size < 3) return RecResult("", 0)
                    val timeSteps = shape[1].toInt()
                    val numClasses = shape[2].toInt()
                    val fb = outTensor.floatBuffer
                    fb.rewind()
                    val flat = FloatArray(fb.remaining())
                    fb.get(flat)

                    val mask = buildAllowedMask(dict, numClasses, whitelist)
                    val spaceIdx = if (numClasses == dict.size + 2) dict.size + 1 else -1

                    val sb = StringBuilder()
                    var prevIdx = 0
                    var probSum = 0.0
                    var charCnt = 0

                    for (t in 0 until timeSteps) {
                        val rowOff = t * numClasses
                        var bestIdx = 0
                        var bestVal = -Float.MAX_VALUE
                        var secondVal = -Float.MAX_VALUE
                        for (c in 0 until numClasses) {
                            if (mask != null && !mask[c]) continue
                            val v = flat[rowOff + c]
                            if (v > bestVal) {
                                secondVal = bestVal
                                bestVal = v
                                bestIdx = c
                            } else if (v > secondVal) {
                                secondVal = v
                            }
                        }
                        if (bestIdx != 0 && bestIdx != prevIdx) {
                            val ch = when {
                                bestIdx in 1..dict.size -> dict[bestIdx - 1]
                                bestIdx == spaceIdx -> " "
                                else -> ""
                            }
                            if (ch.isNotEmpty()) {
                                sb.append(ch)
                                val pEst = if (bestVal in 0f..1.001f) {
                                    bestVal.toDouble()
                                } else {
                                    val margin = (bestVal - secondVal).coerceIn(-10f, 10f).toDouble()
                                    1.0 / (1.0 + exp(-margin))
                                }
                                probSum += pEst
                                charCnt++
                            }
                        }
                        prevIdx = bestIdx
                    }
                    val avgConf = if (charCnt > 0) ((probSum / charCnt) * 100.0).roundToInt().coerceIn(0, 100) else 0
                    return RecResult(sb.toString().trim(), avgConf)
                }
            }
        } catch (_: Throwable) {
            return RecResult("", 0)
        } finally {
            try { if (scaledBmp != null && !scaledBmp.isRecycled) scaledBmp.recycle() } catch (_: Exception) {}
            try { if (paddedBmp != null && !paddedBmp.isRecycled) paddedBmp.recycle() } catch (_: Exception) {}
        }
    }

    private fun runDetOnBitmap(srcBmp: Bitmap): List<DetBox> {
        val ortEnv = env ?: return emptyList()
        val sess = detSession ?: return emptyList()
        val srcW = srcBmp.width
        val srcH = srcBmp.height
        val maxSide = 960
        val scale = min(1.0f, maxSide.toFloat() / max(srcW, srcH).toFloat())
        val detW = max(32, (((srcW * scale) / 32.0f).roundToInt()) * 32)
        val detH = max(32, (((srcH * scale) / 32.0f).roundToInt()) * 32)

        var resized: Bitmap? = null
        try {
            resized = Bitmap.createScaledBitmap(srcBmp, detW, detH, true)
            val pixels = IntArray(detW * detH)
            resized.getPixels(pixels, 0, detW, 0, 0, detW, detH)

            val plane = detW * detH
            val data = FloatArray(3 * plane)
            val m0 = 0.485f; val m1 = 0.456f; val m2 = 0.406f
            val s0 = 0.229f; val s1 = 0.224f; val s2 = 0.225f
            for (i in 0 until plane) {
                val px = pixels[i]
                val r = ((px shr 16) and 0xFF) / 255.0f
                val g = ((px shr 8) and 0xFF) / 255.0f
                val b = (px and 0xFF) / 255.0f
                data[i] = (b - m0) / s0
                data[plane + i] = (g - m1) / s1
                data[2 * plane + i] = (r - m2) / s2
            }

            val probMap: FloatArray
            OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(data), longArrayOf(1L, 3L, detH.toLong(), detW.toLong())).use { tensor ->
                sess.run(Collections.singletonMap(detInputName, tensor)).use { result ->
                    val outTensor = result.get(0) as OnnxTensor
                    val fb = outTensor.floatBuffer
                    fb.rewind()
                    probMap = FloatArray(fb.remaining())
                    fb.get(probMap)
                }
            }
            if (probMap.size < plane) return emptyList()

            // Connected components BFS on prob > 0.30
            val visited = BooleanArray(plane)
            val qx = IntArray(plane)
            val qy = IntArray(plane)
            val boxes = ArrayList<DetBox>()
            val scaleX = srcW.toFloat() / detW.toFloat()
            val scaleY = srcH.toFloat() / detH.toFloat()

            for (y in 0 until detH) {
                val rowOff = y * detW
                for (x in 0 until detW) {
                    val idx = rowOff + x
                    if (visited[idx] || probMap[idx] <= 0.30f) continue
                    var head = 0
                    var tail = 0
                    qx[tail] = x; qy[tail] = y; tail++
                    visited[idx] = true
                    var minX = x; var maxX = x; var minY = y; var maxY = y
                    var scoreSum = 0.0f
                    var cnt = 0

                    while (head < tail) {
                        val cx = qx[head]; val cy = qy[head]; head++
                        val cIdx = cy * detW + cx
                        scoreSum += probMap[cIdx]
                        cnt++
                        if (cx < minX) minX = cx
                        if (cx > maxX) maxX = cx
                        if (cy < minY) minY = cy
                        if (cy > maxY) maxY = cy

                        if (cx > 0 && !visited[cIdx - 1] && probMap[cIdx - 1] > 0.30f) {
                            visited[cIdx - 1] = true; qx[tail] = cx - 1; qy[tail] = cy; tail++
                        }
                        if (cx + 1 < detW && !visited[cIdx + 1] && probMap[cIdx + 1] > 0.30f) {
                            visited[cIdx + 1] = true; qx[tail] = cx + 1; qy[tail] = cy; tail++
                        }
                        if (cy > 0 && !visited[cIdx - detW] && probMap[cIdx - detW] > 0.30f) {
                            visited[cIdx - detW] = true; qx[tail] = cx; qy[tail] = cy - 1; tail++
                        }
                        if (cy + 1 < detH && !visited[cIdx + detW] && probMap[cIdx + detW] > 0.30f) {
                            visited[cIdx + detW] = true; qx[tail] = cx; qy[tail] = cy + 1; tail++
                        }
                    }

                    val bw = maxX - minX + 1
                    val bh = maxY - minY + 1
                    val meanScore = scoreSum / max(1, cnt)
                    if (cnt < 8 || bw < 3 || bh < 3 || meanScore < 0.48f) continue

                    // DBNet unclip expansion
                    val unclip = (1.5f * bw * bh) / (2.0f * (bw + bh))
                    val x0 = max(0, ((minX - unclip) * scaleX).roundToInt())
                    val y0 = max(0, ((minY - unclip) * scaleY).roundToInt())
                    val x1 = min(srcW, ((maxX + 1 + unclip) * scaleX).roundToInt())
                    val y1 = min(srcH, ((maxY + 1 + unclip) * scaleY).roundToInt())
                    if ((x1 - x0) >= 6 && (y1 - y0) >= 6) {
                        boxes.add(DetBox(x0, y0, x1, y1, meanScore))
                    }
                }
            }

            // Sort boxes top-to-bottom, grouping same horizontal line left-to-right
            boxes.sortWith { a, b ->
                val cyA = (a.y0 + a.y1) / 2
                val cyB = (b.y0 + b.y1) / 2
                val hRef = max(10, min(a.y1 - a.y0, b.y1 - b.y0))
                if (kotlin.math.abs(cyA - cyB) <= (hRef * 0.55f)) a.x0 - b.x0 else cyA - cyB
            }
            return if (boxes.size > 220) boxes.subList(0, 220) else boxes
        } catch (_: Throwable) {
            return emptyList()
        } finally {
            try { if (resized != null && !resized.isRecycled) resized.recycle() } catch (_: Exception) {}
        }
    }

    @Synchronized
    fun recognizeCellsBatch(ctx: Context, items: JSONArray): JSONObject {
        if (!ensureInitialized(ctx)) {
            return JSONObject().apply {
                put("ok", false)
                put("fallback", true)
                put("error", "PaddleOCR ONNX modeli hazır değil")
            }
        }
        val outArr = JSONArray()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optString("id", i.toString())
            val b64 = item.optString("b64", "")
            val whitelist = item.optString("whitelist", "__LATIN__")
            val preferLatin = item.optBoolean("preferLatin", false)
            if (b64.isBlank()) {
                outArr.put(JSONObject().apply { put("id", id); put("text", ""); put("conf", 0) })
                continue
            }
            var bmp: Bitmap? = null
            try {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null && bmp.width >= 4 && bmp.height >= 4) {
                    val rr = runRecOnBitmap(bmp, whitelist, preferLatin)
                    outArr.put(JSONObject().apply {
                        put("id", id)
                        put("text", rr.text)
                        put("conf", rr.conf)
                    })
                } else {
                    outArr.put(JSONObject().apply { put("id", id); put("text", ""); put("conf", 0) })
                }
            } catch (_: Throwable) {
                outArr.put(JSONObject().apply { put("id", id); put("text", ""); put("conf", 0) })
            } finally {
                try { if (bmp != null && !bmp.isRecycled) bmp.recycle() } catch (_: Exception) {}
            }
        }
        return JSONObject().apply {
            put("ok", true)
            put("engine", "paddle_v4")
            put("hasLatin", hasLatinModel)
            put("results", outArr)
        }
    }

    @Synchronized
    fun recognizeFullImage(ctx: Context, base64Str: String, preferLatin: Boolean): JSONObject {
        if (!ensureInitialized(ctx)) {
            return JSONObject().apply {
                put("ok", false)
                put("fallback", true)
                put("error", "PaddleOCR ONNX modeli hazır değil")
            }
        }
        var fullBmp: Bitmap? = null
        return try {
            val bytes = Base64.decode(base64Str, Base64.DEFAULT)
            fullBmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw IllegalArgumentException("Görsel çözülemedi")
            val boxes = runDetOnBitmap(fullBmp)
            val linesArr = JSONArray()
            val wordsArr = JSONArray()
            val textParts = ArrayList<String>()
            var confSum = 0
            var confCnt = 0

            for (box in boxes) {
                val cw = (box.x1 - box.x0).coerceAtLeast(1)
                val ch = (box.y1 - box.y0).coerceAtLeast(1)
                if (box.x0 + cw > fullBmp.width || box.y0 + ch > fullBmp.height) continue
                var crop: Bitmap? = null
                try {
                    crop = Bitmap.createBitmap(fullBmp, box.x0, box.y0, cw, ch)
                    val rr = runRecOnBitmap(crop, "__LATIN__", preferLatin)
                    if (rr.text.isNotBlank()) {
                        textParts.add(rr.text)
                        confSum += rr.conf
                        confCnt++
                        val bObj = JSONObject().apply {
                            put("x0", box.x0); put("y0", box.y0); put("x1", box.x1); put("y1", box.y1)
                        }
                        linesArr.put(JSONObject().apply {
                            put("text", rr.text)
                            put("bbox", bObj)
                        })
                        // Also emit word tokens with proportional X bboxes for table row reconstruction
                        val toks = rr.text.split(Regex("\\s+")).filter { it.isNotBlank() }
                        val totalChars = max(1, toks.sumOf { it.length } + max(0, toks.size - 1))
                        var curChar = 0
                        for (tk in toks) {
                            val wx0 = box.x0 + ((curChar.toFloat() / totalChars) * cw).roundToInt()
                            val wx1 = box.x0 + (((curChar + tk.length).toFloat() / totalChars) * cw).roundToInt()
                            wordsArr.put(JSONObject().apply {
                                put("text", tk)
                                put("confidence", rr.conf)
                                put("bbox", JSONObject().apply {
                                    put("x0", wx0); put("y0", box.y0); put("x1", max(wx0 + 2, wx1)); put("y1", box.y1)
                                })
                            })
                            curChar += tk.length + 1
                        }
                    }
                } finally {
                    try { if (crop != null && !crop.isRecycled) crop.recycle() } catch (_: Exception) {}
                }
            }

            JSONObject().apply {
                put("ok", true)
                put("engine", "paddle_v4")
                put("hasLatin", hasLatinModel)
                put("text", textParts.joinToString("\n"))
                put("lines", linesArr)
                put("words", wordsArr)
                put("confidence", if (confCnt > 0) (confSum / confCnt) else 0)
            }
        } catch (e: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("fallback", true)
                put("error", e.message ?: "PaddleOCR hata")
            }
        } finally {
            try { if (fullBmp != null && !fullBmp.isRecycled) fullBmp.recycle() } catch (_: Exception) {}
        }
    }

    @Synchronized
    fun release() {
        try { detSession?.close() } catch (_: Exception) {}
        try { recSession?.close() } catch (_: Exception) {}
        try { recLatinSession?.close() } catch (_: Exception) {}
        detSession = null
        recSession = null
        recLatinSession = null
        initialized = false
    }
}
