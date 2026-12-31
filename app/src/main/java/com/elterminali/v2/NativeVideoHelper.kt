package com.elterminali.v2

import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object NativeVideoHelper {

    fun queryDisplayName(ctx: Context, uri: Uri, fallback: String): String {
        var cursor: Cursor? = null
        return try {
            cursor = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val nm = if (idx >= 0) cursor.getString(idx) else null
                if (!nm.isNullOrBlank()) nm else fallback
            } else fallback
        } catch (_: Exception) {
            fallback
        } finally {
            try { cursor?.close() } catch (_: Exception) {}
        }
    }

    fun inspectVideo(ctx: Context, uri: Uri): JSONObject {
        val mmr = MediaMetadataRetriever()
        var durMs = 0L
        var width = 0
        var height = 0
        var hasAudio = false
        var thumbB64 = ""
        try {
            mmr.setDataSource(ctx, uri)
            durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            width = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            height = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            hasAudio = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) ?: "").equals("yes", true)
            val bmp = mmr.getFrameAtTime(minOf(durMs * 500L, 1_000_000L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            if (bmp != null) {
                val scale = minOf(1f, 360f / maxOf(1, maxOf(bmp.width, bmp.height)))
                val sw = maxOf(1, (bmp.width * scale).toInt())
                val sh = maxOf(1, (bmp.height * scale).toInt())
                val small = Bitmap.createScaledBitmap(bmp, sw, sh, true)
                val baos = ByteArrayOutputStream()
                small.compress(Bitmap.CompressFormat.JPEG, 72, baos)
                thumbB64 = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                if (small != bmp) small.recycle()
                bmp.recycle()
            }
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
        return JSONObject().apply {
            put("ok", durMs > 0L)
            put("uriStr", uri.toString())
            put("name", queryDisplayName(ctx, uri, "video.mp4"))
            put("durationMs", durMs)
            put("width", width)
            put("height", height)
            put("hasAudio", hasAudio)
            put("thumbDataUrl", thumbB64)
        }
    }

    fun inspectAudio(ctx: Context, uri: Uri): JSONObject {
        val mmr = MediaMetadataRetriever()
        var durMs = 0L
        try {
            mmr.setDataSource(ctx, uri)
            durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
        val mime = try { ctx.contentResolver.getType(uri) ?: "" } catch (_: Exception) { "" }
        return JSONObject().apply {
            put("ok", true)
            put("uriStr", uri.toString())
            put("name", queryDisplayName(ctx, uri, "ses.wav"))
            put("durationMs", durMs)
            put("mimeType", mime)
        }
    }

    private fun findTrack(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }

    private fun isMuxerFriendlyAudioMime(mime: String?): Boolean {
        val m = (mime ?: "").lowercase()
        return m == "audio/mp4a-latm" || m == "audio/aac"
    }

    /**
     * Decodes any audio file (.wav, .mp3, .ogg, .flac, etc.) into an AAC-LC M4A temporary file
     * so MediaMuxer can mux it seamlessly into MP4 on all Android versions.
     */
    private fun transcodeAudioToAacM4a(
        ctx: Context,
        audioUri: Uri,
        maxDurationUs: Long,
        tempM4aFile: File,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(ctx, audioUri, null)
            val aTrack = findTrack(extractor, "audio/")
            if (aTrack < 0) return false
            extractor.selectTrack(aTrack)
            val inFormat = extractor.getTrackFormat(aTrack)
            val inMime = inFormat.getString(MediaFormat.KEY_MIME) ?: return false
            val sampleRate = if (inFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            val channelCount = if (inFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) minOf(2, maxOf(1, inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT))) else 2

            // Create AAC-LC encoder
            val encFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            muxer = MediaMuxer(tempM4aFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxTrack = -1
            var muxStarted = false
            val encInfo = MediaCodec.BufferInfo()
            val bytesPerSampleFrame = maxOf(2, channelCount * 2)
            var totalPcmBytesWritten = 0L

            fun drainEncoder(eos: Boolean) {
                while (true) {
                    val outIdx = encoder.dequeueOutputBuffer(encInfo, if (eos) 10_000L else 0L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!eos) return
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxStarted) {
                                muxTrack = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxStarted = true
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = encoder.getOutputBuffer(outIdx)
                            if (outBuf != null && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encInfo.size > 0 && muxStarted) {
                                outBuf.position(encInfo.offset)
                                outBuf.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(muxTrack, outBuf, encInfo)
                            }
                            encoder.releaseOutputBuffer(outIdx, false)
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                        }
                    }
                }
            }

            fun feedPcmToEncoder(pcmBytes: ByteArray, length: Int) {
                var offset = 0
                while (offset < length) {
                    val inIdx = encoder.dequeueInputBuffer(15_000L)
                    if (inIdx >= 0) {
                        val dst = encoder.getInputBuffer(inIdx) ?: continue
                        dst.clear()
                        val chunk = minOf(dst.remaining(), length - offset)
                        dst.put(pcmBytes, offset, chunk)
                        val ptsUs = (totalPcmBytesWritten * 1_000_000L) / (sampleRate.toLong() * bytesPerSampleFrame.toLong())
                        encoder.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
                        totalPcmBytesWritten += chunk
                        offset += chunk
                    }
                    drainEncoder(false)
                }
            }

            if (inMime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                // Direct raw PCM / WAV stream!
                val rawBuf = ByteBuffer.allocate(32768)
                val tmpArr = ByteArray(32768)
                while (true) {
                    val pts = extractor.sampleTime
                    if (pts < 0 || pts > maxDurationUs + 250_000L) break
                    rawBuf.clear()
                    val read = extractor.readSampleData(rawBuf, 0)
                    if (read <= 0) break
                    rawBuf.position(0)
                    rawBuf.get(tmpArr, 0, read)
                    feedPcmToEncoder(tmpArr, read)
                    extractor.advance()
                    val pct = 20 + ((pts.toFloat() / maxOf(1L, maxDurationUs)) * 35f).toInt().coerceIn(0, 35)
                    onProgress(pct, "Ses kodlanıyor (AAC)...")
                }
            } else {
                // Decode compressed audio (mp3, ogg, flac, etc.) -> PCM -> AAC
                decoder = MediaCodec.createDecoderByType(inMime)
                decoder.configure(inFormat, null, null, 0)
                decoder.start()
                val decInfo = MediaCodec.BufferInfo()
                var decInDone = false
                var decOutDone = false
                while (!decOutDone) {
                    if (!decInDone) {
                        val inIdx = decoder.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)!!
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val sampleTime = extractor.sampleTime
                            if (sampleSize < 0 || sampleTime > maxDurationUs + 250_000L) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                decInDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 10_000L)
                    if (outIdx >= 0) {
                        val outBuf = decoder.getOutputBuffer(outIdx)
                        if (outBuf != null && decInfo.size > 0) {
                            val arr = ByteArray(decInfo.size)
                            outBuf.position(decInfo.offset)
                            outBuf.get(arr)
                            feedPcmToEncoder(arr, arr.size)
                            val pct = 20 + ((decInfo.presentationTimeUs.toFloat() / maxOf(1L, maxDurationUs)) * 35f).toInt().coerceIn(0, 35)
                            onProgress(pct, "Ses dönüştürülüyor...")
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) decOutDone = true
                    }
                }
            }

            // Signal EOS to AAC encoder
            val eosIdx = encoder.dequeueInputBuffer(15_000L)
            if (eosIdx >= 0) {
                val ptsUs = (totalPcmBytesWritten * 1_000_000L) / (sampleRate.toLong() * bytesPerSampleFrame.toLong())
                encoder.queueInputBuffer(eosIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drainEncoder(true)
            return muxStarted && tempM4aFile.exists() && tempM4aFile.length() > 100L
        } catch (_: Exception) {
            return false
        } finally {
            try { extractor.release() } catch (_: Exception) {}
            try { decoder?.stop(); decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    fun trimAndMixVideo(
        ctx: Context,
        videoUri: Uri,
        startMs: Long,
        endMs: Long,
        audioMode: String, // "keep" | "mute" | "replace"
        extAudioUri: Uri?,
        outFile: File,
        onProgress: (Int, String) -> Unit
    ): Pair<Boolean, String> {
        val vExtractor = MediaExtractor()
        var extAudioExtractor: MediaExtractor? = null
        var tempAacFile: File? = null
        var muxer: MediaMuxer? = null
        try {
            onProgress(5, "Video analiz ediliyor...")
            val mmr = MediaMetadataRetriever()
            var rotation = 0
            try {
                mmr.setDataSource(ctx, videoUri)
                rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            } catch (_: Exception) {
            } finally {
                try { mmr.release() } catch (_: Exception) {}
            }

            vExtractor.setDataSource(ctx, videoUri, null)
            val vTrackIn = findTrack(vExtractor, "video/")
            if (vTrackIn < 0) return Pair(false, "Video kanalı bulunamadı.")
            val aTrackIn = if (audioMode == "keep") findTrack(vExtractor, "audio/") else -1

            val startUs = maxOf(0L, startMs * 1000L)
            val endUs = maxOf(startUs + 500_000L, endMs * 1000L)
            val targetDurUs = endUs - startUs

            var extTrackIn = -1
            if (audioMode == "replace" && extAudioUri != null) {
                onProgress(15, "Harici ses hazırlanıyor...")
                val probe = MediaExtractor()
                var needTranscode = true
                try {
                    probe.setDataSource(ctx, extAudioUri, null)
                    val t = findTrack(probe, "audio/")
                    if (t >= 0) {
                        val mime = probe.getTrackFormat(t).getString(MediaFormat.KEY_MIME)
                        if (isMuxerFriendlyAudioMime(mime)) needTranscode = false
                    }
                } catch (_: Exception) {
                } finally {
                    try { probe.release() } catch (_: Exception) {}
                }

                val readyUri = if (needTranscode) {
                    tempAacFile = File(ctx.cacheDir, "et_tmp_aac_${System.currentTimeMillis()}.m4a")
                    val okEnc = transcodeAudioToAacM4a(ctx, extAudioUri, targetDurUs, tempAacFile, onProgress)
                    if (!okEnc) return Pair(false, "Seçilen ses dosyası AAC formatına dönüştürülemedi.")
                    Uri.fromFile(tempAacFile)
                } else {
                    extAudioUri
                }

                extAudioExtractor = MediaExtractor()
                if (readyUri.scheme == "file") {
                    extAudioExtractor.setDataSource(readyUri.path!!)
                } else {
                    extAudioExtractor.setDataSource(ctx, readyUri, null)
                }
                extTrackIn = findTrack(extAudioExtractor, "audio/")
                if (extTrackIn < 0) return Pair(false, "Seçilen ses dosyasında ses kanalı bulunamadı.")
            }

            onProgress(58, "MP4 dosyası oluşturuluyor...")
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation in listOf(90, 180, 270)) muxer.setOrientationHint(rotation)

            val vTrackOut = muxer.addTrack(vExtractor.getTrackFormat(vTrackIn))
            var aTrackOut = -1
            if (audioMode == "keep" && aTrackIn >= 0) {
                aTrackOut = muxer.addTrack(vExtractor.getTrackFormat(aTrackIn))
            } else if (audioMode == "replace" && extAudioExtractor != null && extTrackIn >= 0) {
                aTrackOut = muxer.addTrack(extAudioExtractor.getTrackFormat(extTrackIn))
            }
            muxer.start()

            val buffer = ByteBuffer.allocate(1024 * 1024)
            val info = MediaCodec.BufferInfo()

            // 1) Copy Video track
            vExtractor.selectTrack(vTrackIn)
            vExtractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var baseVideoPtsUs = -1L
            var lastVideoOutPtsUs = 0L
            while (true) {
                val sampleSize = vExtractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val pts = vExtractor.sampleTime
                if (pts > endUs) break
                if (baseVideoPtsUs < 0L) baseVideoPtsUs = pts
                val adjPts = maxOf(0L, pts - baseVideoPtsUs)
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = adjPts
                var flags = 0
                if ((vExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                }
                info.flags = flags
                muxer.writeSampleData(vTrackOut, buffer, info)
                lastVideoOutPtsUs = maxOf(lastVideoOutPtsUs, adjPts)
                vExtractor.advance()
                val pct = 60 + ((adjPts.toFloat() / maxOf(1L, targetDurUs)) * 22f).toInt().coerceIn(0, 22)
                onProgress(pct, "Video kırpılıyor...")
            }
            vExtractor.unselectTrack(vTrackIn)

            val actualVideoDurUs = maxOf(500_000L, lastVideoOutPtsUs)

            // 2) Copy Audio track (original or external)
            if (audioMode == "keep" && aTrackIn >= 0 && aTrackOut >= 0) {
                val audioBaseUs = if (baseVideoPtsUs >= 0L) baseVideoPtsUs else startUs
                vExtractor.selectTrack(aTrackIn)
                vExtractor.seekTo(audioBaseUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                while (true) {
                    val sampleSize = vExtractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) break
                    val pts = vExtractor.sampleTime
                    if (pts < audioBaseUs) { vExtractor.advance(); continue }
                    if (pts > audioBaseUs + actualVideoDurUs + 50_000L) break
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = maxOf(0L, pts - audioBaseUs)
                    info.flags = if ((vExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    muxer.writeSampleData(aTrackOut, buffer, info)
                    vExtractor.advance()
                }
                vExtractor.unselectTrack(aTrackIn)
            } else if (audioMode == "replace" && extAudioExtractor != null && extTrackIn >= 0 && aTrackOut >= 0) {
                onProgress(86, "Ses videoya birleştiriliyor...")
                extAudioExtractor.selectTrack(extTrackIn)
                extAudioExtractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                var baseExtPts = -1L
                while (true) {
                    val sampleSize = extAudioExtractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) break
                    val pts = extAudioExtractor.sampleTime
                    if (pts < 0L) break
                    if (baseExtPts < 0L) baseExtPts = pts
                    val adjPts = maxOf(0L, pts - baseExtPts)
                    if (adjPts > actualVideoDurUs + 50_000L) break
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = adjPts
                    info.flags = if ((extAudioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    muxer.writeSampleData(aTrackOut, buffer, info)
                    extAudioExtractor.advance()
                }
            }

            onProgress(98, "Dosya tamamlanıyor...")
            return Pair(true, "Tamamlandı")
        } catch (e: Exception) {
            return Pair(false, e.message ?: "Video işlenirken hata oluştu.")
        } finally {
            try { vExtractor.release() } catch (_: Exception) {}
            try { extAudioExtractor?.release() } catch (_: Exception) {}
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { tempAacFile?.delete() } catch (_: Exception) {}
        }
    }
}
