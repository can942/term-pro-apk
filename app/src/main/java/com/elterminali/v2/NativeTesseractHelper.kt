package com.elterminali.v2

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.googlecode.tesseract.android.TessBaseAPI
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

object NativeTesseractHelper {
    private const val TESS_DIR_NAME = "tesseract"
    private const val TESS_LANG = "eng"
    private const val ASSET_TRAINEDDATA = "tessdata/eng.traineddata"
    private var api: TessBaseAPI? = null
    private var initFailed = false

    @Synchronized
    private fun ensureTessDataCopied(ctx: Context): File? {
        val baseDir = File(ctx.applicationContext.filesDir, TESS_DIR_NAME)
        val tessDir = File(baseDir, "tessdata")
        if (!tessDir.exists()) tessDir.mkdirs()
        val dstFile = File(tessDir, "$TESS_LANG.traineddata")
        if (dstFile.exists() && dstFile.length() > 100_000L) {
            return baseDir
        }
        return try {
            ctx.applicationContext.assets.open(ASSET_TRAINEDDATA).use { input ->
                FileOutputStream(dstFile).use { output ->
                    val buf = ByteArray(16384)
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        output.write(buf, 0, r)
                    }
                    output.flush()
                }
            }
            if (dstFile.exists() && dstFile.length() > 100_000L) baseDir else null
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    private fun getOrInitApi(ctx: Context): TessBaseAPI? {
        if (api != null) return api
        if (initFailed) return null
        val baseDir = ensureTessDataCopied(ctx)
        if (baseDir == null) {
            initFailed = true
            return null
        }
        return try {
            val t = TessBaseAPI()
            val ok = t.init(baseDir.absolutePath, TESS_LANG)
            if (ok) {
                t.setVariable("load_system_dawg", "0")
                t.setVariable("load_freq_dawg", "0")
                api = t
                t
            } else {
                try { t.recycle() } catch (_: Exception) {}
                initFailed = true
                null
            }
        } catch (_: Throwable) {
            initFailed = true
            null
        }
    }

    @Synchronized
    fun isReady(ctx: Context): Boolean {
        return getOrInitApi(ctx) != null
    }

    @Synchronized
    fun recognizeBatch(ctx: Context, items: JSONArray): JSONObject {
        val tess = getOrInitApi(ctx)
        if (tess == null) {
            return JSONObject().apply {
                put("ok", false)
                put("fallback", true)
                put("error", "Tesseract dil verisi bulunamadı")
            }
        }
        val outArr = JSONArray()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optString("id", i.toString())
            val b64 = item.optString("b64", "")
            val whitelist = item.optString("whitelist", "")
            val psm = item.optInt("psm", TessBaseAPI.PageSegMode.PSM_SINGLE_LINE)
            if (b64.isBlank()) {
                outArr.put(JSONObject().apply {
                    put("id", id)
                    put("text", "")
                    put("conf", 0)
                })
                continue
            }
            var bmp: Bitmap? = null
            try {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null) {
                    tess.setPageSegMode(psm)
                    tess.setVariable(TessBaseAPI.VAR_CHAR_WHITELIST, whitelist)
                    tess.setImage(bmp)
                    val txt = (tess.utF8Text ?: "").trim()
                    val conf = try { tess.meanConfidence() } catch (_: Exception) { 0 }
                    tess.clear()
                    outArr.put(JSONObject().apply {
                        put("id", id)
                        put("text", txt)
                        put("conf", conf)
                    })
                } else {
                    outArr.put(JSONObject().apply {
                        put("id", id)
                        put("text", "")
                        put("conf", 0)
                    })
                }
            } catch (_: Throwable) {
                try { tess.clear() } catch (_: Exception) {}
                outArr.put(JSONObject().apply {
                    put("id", id)
                    put("text", "")
                    put("conf", 0)
                })
            } finally {
                try {
                    if (bmp != null && !bmp.isRecycled) bmp.recycle()
                } catch (_: Exception) {}
            }
        }
        return JSONObject().apply {
            put("ok", true)
            put("results", outArr)
        }
    }

    @Synchronized
    fun release() {
        try { api?.recycle() } catch (_: Exception) {}
        api = null
    }
}
