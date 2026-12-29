package com.example.gesture_app

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import kotlin.math.max
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * Samples exactly [PipelineConfig.NUM_FRAMES] frames from a video without decoding
 * the whole thing: indices = round(linspace(0, n-1, 32)), then seek to each index.
 */
class FrameSampler(private val videoPath: String) : AutoCloseable {

    private val retriever = MediaMetadataRetriever().apply { setDataSource(videoPath) }

    val durationMs: Long =
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
    val rotation: Int =
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
    private val width: Int =
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
    private val height: Int =
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0

    /** True frame count from the container if available, else estimated from duration x 30 fps. */
    val frameCount: Int
    val frameCountEstimated: Boolean

    init {
        val n = if (Build.VERSION.SDK_INT >= 28)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
        else null
        if (n != null && n > 0) {
            frameCount = n
            frameCountEstimated = false
        } else {
            frameCount = max(1, (durationMs / 1000.0 * 30).roundToInt())
            frameCountEstimated = true
        }
    }

    /** round(linspace(0, n-1, count)); kotlin.math.round = round-half-to-even, same as numpy. */
    fun sampleIndices(count: Int = PipelineConfig.NUM_FRAMES): IntArray {
        val last = (frameCount - 1).toDouble()
        return IntArray(count) { i ->
            if (count == 1) 0 else round(i * last / (count - 1)).toInt()
        }
    }

    /** Which decoder delivered the frames of the last [decodeSampled] call (for logs). */
    var lastDecoder = ""
        private set

    /**
     * Decodes each distinct index in [indices] (ascending) once and hands it to [onFrame],
     * in ascending order.
     *
     * Primary path: [CodecFrameDecoder], one sequential MediaCodec pass that converts only
     * the sampled frames to bitmaps. If it fails or the stream has fewer frames than
     * expected, the remaining frames come from MediaMetadataRetriever ([retrieverDecode]).
     */
    fun decodeSampled(indices: IntArray, onFrame: (index: Int, bitmap: Bitmap) -> Unit) {
        val wanted = indices.distinct().sorted()
        var delivered = 0
        try {
            delivered = CodecFrameDecoder(videoPath).decode(wanted) { idx, bmp ->
                onFrame(idx, orientAndScale(bmp))
                delivered++
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "MediaCodec decode failed after $delivered frames, falling back to MediaMetadataRetriever: $e")
        }
        if (delivered >= wanted.size) {
            lastDecoder = "MediaCodec"
            return
        }
        Log.w(TAG, "MediaCodec delivered $delivered/${wanted.size} frames; retriever decodes the rest")
        lastDecoder = if (delivered == 0) "MediaMetadataRetriever" else "MediaCodec+MediaMetadataRetriever"
        retrieverDecode(wanted.subList(delivered, wanted.size), onFrame)
    }

    /**
     * MediaMetadataRetriever fallback:
     *  - dense (short clips, n <= 6*32): one sequential decoder pass per chunk of
     *    [CHUNK] frames via getFramesAtIndex. getFrameAtIndex would restart the decoder
     *    and re-decode from the previous keyframe for every sampled frame.
     *  - sparse (long videos): seek to each index with getFrameAtIndex.
     */
    private fun retrieverDecode(wanted: List<Int>, onFrame: (index: Int, bitmap: Bitmap) -> Unit) {
        if (wanted.isEmpty()) return
        val dense = Build.VERSION.SDK_INT >= 28 && !frameCountEstimated &&
            frameCount <= DENSE_MAX_FACTOR * PipelineConfig.NUM_FRAMES
        if (!dense) {
            for (idx in wanted) onFrame(idx, frameAt(idx))
            return
        }
        val params = MediaMetadataRetriever.BitmapParams().apply { preferredConfig = Bitmap.Config.ARGB_8888 }
        var w = 0
        while (w < wanted.size) {
            val start = wanted[w]
            val end = minOf(start + CHUNK - 1, wanted.last(), frameCount - 1)
            val frames: List<Bitmap> = try {
                retriever.getFramesAtIndex(start, end - start + 1, params)
            } catch (e: Exception) {
                Log.w(TAG, "getFramesAtIndex($start..$end) failed, falling back per frame: $e")
                emptyList()
            }
            if (frames.size != end - start + 1) {
                frames.forEach { it.recycle() }
                while (w < wanted.size && wanted[w] <= end) { onFrame(wanted[w], frameAt(wanted[w])); w++ }
                continue
            }
            for ((k, bmp) in frames.withIndex()) {
                val idx = start + k
                if (w < wanted.size && wanted[w] == idx) {
                    onFrame(idx, orientAndScale(bmp)); w++
                } else {
                    bmp.recycle() // decoded on the way, not sampled
                }
            }
        }
    }

    /** Decodes the frame at [index] (display-oriented, ARGB_8888). */
    fun frameAt(index: Int): Bitmap {
        var bmp: Bitmap? = null
        if (Build.VERSION.SDK_INT >= 28 && !frameCountEstimated) {
            bmp = try {
                val params = MediaMetadataRetriever.BitmapParams().apply {
                    preferredConfig = Bitmap.Config.ARGB_8888
                }
                retriever.getFrameAtIndex(index, params)
            } catch (e: Exception) {
                Log.w(TAG, "getFrameAtIndex($index) failed, falling back to time seek: $e")
                null
            }
        }
        if (bmp == null) {
            // Fallback: seek by timestamp to the closest frame.
            val timeUs = if (frameCount <= 1) 0L
            else (index.toDouble() / frameCount * durationMs * 1000).toLong()
            bmp = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: throw IllegalStateException("Could not decode frame $index of $videoPath")
        }
        return orientAndScale(bmp)
    }

    /**
     * Makes sure the frame is upright (some devices return frames without the
     * container rotation applied) and not needlessly large.
     */
    private fun orientAndScale(src: Bitmap): Bitmap {
        var bmp = if (src.config != Bitmap.Config.ARGB_8888) src.copy(Bitmap.Config.ARGB_8888, false) else src

        val displayPortrait = if (rotation % 180 == 0) height > width else width > height
        val bmpPortrait = bmp.height > bmp.width
        if (rotation != 0 && width != height && displayPortrait != bmpPortrait) {
            val m = Matrix().apply { postRotate(rotation.toFloat()) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }

        val longSide = max(bmp.width, bmp.height)
        if (longSide > PipelineConfig.MAX_FRAME_SIDE) {
            val s = PipelineConfig.MAX_FRAME_SIDE.toFloat() / longSide
            bmp = Bitmap.createScaledBitmap(bmp, (bmp.width * s).roundToInt(), (bmp.height * s).roundToInt(), true)
        }
        return bmp
    }

    fun describe(): String =
        "n=$frameCount${if (frameCountEstimated) " (estimated)" else ""}, ${width}x$height, " +
            "rotation=$rotation, duration=${durationMs}ms"

    override fun close() {
        retriever.release()
    }

    companion object {
        private const val TAG = "GesturePipeline"
        private const val CHUNK = 12            // frames per sequential decode (~25 MB at 960x540)
        private const val DENSE_MAX_FACTOR = 6  // sequential decode if n <= 6 * 32 frames
    }
}
