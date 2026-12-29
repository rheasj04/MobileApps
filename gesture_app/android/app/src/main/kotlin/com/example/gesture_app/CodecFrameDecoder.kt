package com.example.gesture_app

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.nio.ByteBuffer

/**
 * Fast frame sampler: one sequential hardware decode pass (MediaExtractor + MediaCodec,
 * YUV420 flexible, ByteBuffer output, no Surface). Every frame is decoded (that is what
 * the codec has to do anyway), but only the sampled frame indices are converted to
 * ARGB_8888; the rest are released without conversion. Decoding stops after the last
 * sampled index.
 *
 * Frame index k = the k-th decoded output frame, i.e. presentation order, which is the
 * same indexing MediaMetadataRetriever.getFrameAtIndex uses.
 *
 * Output bitmaps are the raw coded orientation (no rotation applied) and respect the
 * codec's crop rectangle; the caller applies the container rotation.
 */
class CodecFrameDecoder(private val videoPath: String) {

    /**
     * Decodes [wanted] (sorted, distinct frame indices) and calls [onFrame] for each, in order.
     * Returns how many of [wanted] were delivered (a prefix). Less than wanted.size means the
     * stream ended early; the caller should fetch the rest another way.
     * Throws on codec errors before anything was delivered; the caller then falls back.
     */
    fun decode(wanted: List<Int>, onFrame: (index: Int, bitmap: Bitmap) -> Unit): Int {
        if (wanted.isEmpty()) return 0
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(videoPath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IllegalStateException("No video track in $videoPath")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )

            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(format, null, null, 0)
            c.start()

            val info = MediaCodec.BufferInfo()
            val converter = YuvConverter()
            var inputDone = false
            var outIndex = 0      // index of the next decoded output frame
            var w = 0             // next position in [wanted]
            var lastProgress = SystemClock.elapsedRealtime()

            while (w < wanted.size) {
                if (!inputDone) {
                    val inIdx = c.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = c.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            c.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = c.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIdx >= 0) {
                    lastProgress = SystemClock.elapsedRealtime()
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (info.size > 0) {
                        if (outIndex == wanted[w]) {
                            val image = c.getOutputImage(outIdx)
                                ?: throw IllegalStateException("No output image for frame $outIndex")
                            val bmp = try {
                                converter.toBitmap(image, c.outputFormat)
                            } finally {
                                image.close()
                            }
                            c.releaseOutputBuffer(outIdx, false)
                            onFrame(outIndex, bmp)
                            w++
                        } else {
                            c.releaseOutputBuffer(outIdx, false) // not sampled: no conversion
                        }
                        outIndex++
                    } else {
                        c.releaseOutputBuffer(outIdx, false)
                    }
                    if (eos) break
                } else if (SystemClock.elapsedRealtime() - lastProgress > STALL_MS) {
                    throw IllegalStateException("Decoder stalled at frame $outIndex")
                }
            }
            return w
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    /** YUV_420_888 -> ARGB_8888 with fixed-point BT.601/BT.709, limited/full range per the codec's output format. */
    private class YuvConverter {
        private var yBuf = ByteArray(0)
        private var uBuf = ByteArray(0)
        private var vBuf = ByteArray(0)
        private var pixels = IntArray(0)

        private fun copy(src: ByteBuffer, dst: ByteArray): ByteArray {
            val n = src.remaining()
            val out = if (dst.size >= n) dst else ByteArray(n)
            src.get(out, 0, n)
            return out
        }

        fun toBitmap(image: Image, outFormat: MediaFormat): Bitmap {
            val crop = image.cropRect
            val w = crop.width()
            val h = crop.height()
            val planes = image.planes
            yBuf = copy(planes[0].buffer.duplicate(), yBuf)
            uBuf = copy(planes[1].buffer.duplicate(), uBuf)
            vBuf = copy(planes[2].buffer.duplicate(), vBuf)
            val yRow = planes[0].rowStride
            val yPix = planes[0].pixelStride
            val uRow = planes[1].rowStride
            val uPix = planes[1].pixelStride
            val vRow = planes[2].rowStride
            val vPix = planes[2].pixelStride
            if (pixels.size < w * h) pixels = IntArray(w * h)

            val bt709 = outFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD) &&
                outFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD) == MediaFormat.COLOR_STANDARD_BT709
            val full = outFormat.containsKey(MediaFormat.KEY_COLOR_RANGE) &&
                outFormat.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL
            // Coefficients x1024: R = Y + rv*V; G = Y - gu*U - gv*V; B = Y + bu*U
            val ys: Int; val yo: Int; val rv: Int; val gu: Int; val gv: Int; val bu: Int
            if (full) {
                ys = 1024; yo = 0
                if (bt709) { rv = 1613; gu = 192; gv = 479; bu = 1900 } else { rv = 1436; gu = 352; gv = 731; bu = 1815 }
            } else {
                ys = 1192; yo = 16
                if (bt709) { rv = 1836; gu = 218; gv = 546; bu = 2163 } else { rv = 1634; gu = 400; gv = 833; bu = 2066 }
            }

            convert(yBuf, uBuf, vBuf, yRow, yPix, uRow, uPix, vRow, vPix,
                crop.left, crop.top, w, h, pixels, ys, yo, rv, gu, gv, bu)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            return bmp
        }

        /** Hot loop, kept separate so [CodecFrameDecoder.warmUp] can get it JIT-compiled before the first video. */
        fun convert(
            yb: ByteArray, ub: ByteArray, vb: ByteArray,
            yRow: Int, yPix: Int, uRow: Int, uPix: Int, vRow: Int, vPix: Int,
            x0: Int, y0: Int, w: Int, h: Int, px: IntArray,
            ys: Int, yo: Int, rv: Int, gu: Int, gv: Int, bu: Int,
        ) {
            var o = 0
            for (row in 0 until h) {
                val sy = y0 + row
                val yBase = sy * yRow
                val uBase = (sy shr 1) * uRow
                val vBase = (sy shr 1) * vRow
                for (col in 0 until w) {
                    val sx = x0 + col
                    var yy = ((yb[yBase + sx * yPix].toInt() and 0xFF) - yo) * ys
                    if (yy < 0) yy = 0
                    val cx = sx shr 1
                    val u = (ub[uBase + cx * uPix].toInt() and 0xFF) - 128
                    val v = (vb[vBase + cx * vPix].toInt() and 0xFF) - 128
                    var r = (yy + rv * v) shr 10
                    var g = (yy - gu * u - gv * v) shr 10
                    var b = (yy + bu * u) shr 10
                    if (r < 0) r = 0 else if (r > 255) r = 255
                    if (g < 0) g = 0 else if (g > 255) g = 255
                    if (b < 0) b = 0 else if (b > 255) b = 255
                    px[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
    }

    companion object {
        private const val TIMEOUT_US = 5_000L
        private const val STALL_MS = 3_000L

        /**
         * One-time process warm-up so the first real video is not slower than the rest:
         * runs the YUV->ARGB loop on a synthetic 960x540 NV12 frame (gets it JIT-compiled)
         * and creates/releases an H.264 decoder (loads the codec libraries).
         */
        fun warmUp() {
            val w = 960; val h = 540
            val y = ByteArray(w * h) { 100 }
            val uv = ByteArray(w * h / 2) { 128.toByte() }
            val px = IntArray(w * h)
            val conv = YuvConverter()
            repeat(6) {
                conv.convert(y, uv, uv, w, 1, w, 2, w, 2, 0, 0, w, h, px, 1192, 16, 1634, 400, 833, 2066)
            }
            try {
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).release()
            } catch (_: Exception) {}
        }
    }
}
