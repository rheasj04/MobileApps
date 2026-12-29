package com.example.gesture_app

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ModelMissingException(msg: String) : Exception(msg)

/**
 * Full on-device pipeline for one video:
 *   1. sample 32 frame indices = round(linspace(0, n-1, 32)) and seek to just those frames
 *   2. MediaPipe Pose + Hand Landmarker -> 54 joints per frame (dataset order)
 *   3. body + hand normalization (port of reference/), then -0.5
 *   4. flatten to 32 x 108
 *   5. quantize with the model's own input scale/zero-point, run gesture_int8.tflite, argmax
 * All public methods must be called from one background thread (MainActivity's worker).
 */
class GestureClassifier(private val context: Context) : AutoCloseable {

    companion object {
        private const val TAG = "GesturePipeline"
        private const val DECODE_QUEUE = 4 // decoded frames buffered ahead of landmark extraction
    }

    private class Decoded(val index: Int, val bitmap: Bitmap?, val error: Throwable?)

    private val modelPresent: Boolean by lazy { Assets.exists(context, PipelineConfig.ASSET_GESTURE_MODEL) }
    private var extractor: LandmarkExtractor? = null
    private var extractorFresh = false
    private var model: GestureModel? = null
    private val decodeThread: ExecutorService = Executors.newSingleThreadExecutor()

    /**
     * MediaPipe runs in VIDEO (tracking) mode, so every video needs trackers with no
     * state from the previous one. They are created ahead of time by [prepareForNextVideo]
     * (called after each result is sent), so creating them is not part of the timed step.
     */
    private fun freshExtractor(): LandmarkExtractor {
        if (!extractorFresh || extractor == null) {
            extractor?.close()
            val ex = LandmarkExtractor(context)
            // The first detect call has one-time setup cost; pay it here on a blank frame.
            val blank = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            ex.extract(blank)
            blank.recycle()
            extractor = ex
            extractorFresh = true
        }
        return extractor!!
    }

    /** Builds clean trackers for the next video. Runs on the worker thread after a result is sent. */
    fun prepareForNextVideo(force: Boolean = false) {
        if (force) extractorFresh = false
        try {
            freshExtractor()
        } catch (e: Exception) {
            Log.e(TAG, "Preparing MediaPipe failed", e)
        }
    }

    private fun model(): GestureModel {
        model?.let { return it }
        if (!modelPresent) {
            throw ModelMissingException(
                "${PipelineConfig.ASSET_GESTURE_MODEL} is not bundled. Copy it into gesture_app/assets/ and rebuild."
            )
        }
        return GestureModel(context).also { model = it }
    }

    /**
     * Loads MediaPipe and the TFLite model and runs each once, so the first real
     * classification is not charged with one-time initialization.
     */
    fun warmUp() {
        val t = SystemClock.elapsedRealtime()
        try {
            CodecFrameDecoder.warmUp()
        } catch (e: Exception) {
            Log.w(TAG, "Decoder warm-up failed: $e")
        }
        // GPU programs/buffers for a full-size frame are set up per process: do it once here
        // on a typical camera-sized blank frame (the per-video trackers below reuse them).
        try {
            LandmarkExtractor(context).use { it.extract(Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888)) }
        } catch (e: Exception) {
            Log.w(TAG, "MediaPipe full-size warm-up failed: $e")
        }
        prepareForNextVideo()
        try {
            model().run(FloatArray(PipelineConfig.NUM_FRAMES * PipelineConfig.FEATURES_PER_FRAME))
        } catch (e: ModelMissingException) {
            Log.w(TAG, e.message ?: "model missing")
        } catch (e: Exception) {
            Log.e(TAG, "Model warm-up failed", e)
        }
        Log.i(TAG, "Warm-up done in ${SystemClock.elapsedRealtime() - t} ms")
    }

    /** [dumpTo]: if set, writes sampled indices, RAW joints and the final model input there as JSON (debug). */
    fun classify(videoPath: String, dumpTo: File? = null): Map<String, Any> {
        require(File(videoPath).isFile) { "Video not found: $videoPath" }
        val t0 = SystemClock.elapsedRealtimeNanos()
        val ex = freshExtractor()
        extractorFresh = false // this one now carries tracking state from this video

        // ---- 1 + 2: sample frames and extract landmarks (decode streams ahead on its own thread) ----
        val raw: Array<FloatArray>
        val decodeNs = LongArray(1)
        var landmarkNs = 0L
        var decoderName = ""
        var sampledIndices = IntArray(0)
        var frameCount = 0
        FrameSampler(videoPath).use { sampler ->
            val indices = sampler.sampleIndices()
            sampledIndices = indices
            frameCount = sampler.frameCount
            Log.i(TAG, "Video: ${sampler.describe()} | indices=${indices.contentToString()}")

            val queue = ArrayBlockingQueue<Decoded>(DECODE_QUEUE)
            val job = decodeThread.submit {
                var mark = SystemClock.elapsedRealtimeNanos()
                try {
                    sampler.decodeSampled(indices) { idx, bmp ->
                        decodeNs[0] += SystemClock.elapsedRealtimeNanos() - mark
                        queue.put(Decoded(idx, bmp, null))
                        mark = SystemClock.elapsedRealtimeNanos()
                    }
                } catch (t: Throwable) {
                    queue.put(Decoded(-1, null, t))
                }
            }

            val cache = HashMap<Int, FloatArray>() // repeated indices (videos shorter than 32 frames)
            try {
                raw = Array(indices.size) { i ->
                    val idx = indices[i]
                    cache[idx]?.copyOf() ?: run {
                        val item = queue.take()
                        item.error?.let { throw it }
                        check(item.index == idx) { "Decoder returned frame ${item.index}, expected $idx" }
                        val bmp = item.bitmap!!
                        if (i == 0) Log.i(TAG, "Decoded frame size ${bmp.width}x${bmp.height}")
                        val s = SystemClock.elapsedRealtimeNanos()
                        val joints = ex.extract(bmp)
                        landmarkNs += SystemClock.elapsedRealtimeNanos() - s
                        bmp.recycle()
                        cache[idx] = joints
                        joints.copyOf()
                    }
                }
            } finally {
                // Let the decoder finish (drain the queue) before the retriever is released.
                while (!job.isDone) queue.poll(20, TimeUnit.MILLISECONDS)?.bitmap?.recycle()
                runCatching { job.get() }
                queue.forEach { it.bitmap?.recycle() }
            }
            decoderName = sampler.lastDecoder
        }
        val tExtract = SystemClock.elapsedRealtimeNanos()

        for (i in 0 until minOf(PipelineConfig.LOG_FIRST_FRAMES, raw.size)) {
            ex.logFrame("RAW frame $i", raw[i])
        }
        val handFrames = intArrayOf(0, 0)
        val bodyFrames = raw.count { it[0] != 0f || it[2] != 0f }
        for (f in raw) for (h in 0..1) if (f[2 * (12 + 21 * h)] != 0f) handFrames[h]++
        Log.i(TAG, "Detections over ${raw.size} frames: body=$bodyFrames hand_0=${handFrames[0]} hand_1=${handFrames[1]}")

        // ---- 3 + 4: normalize exactly like training, flatten to 32 x 108 ----
        val rawCopy = if (dumpTo != null) raw.map { it.copyOf() } else null
        PoseNormalizer.normalize(raw)
        val input = FloatArray(PipelineConfig.NUM_FRAMES * PipelineConfig.FEATURES_PER_FRAME)
        for (i in raw.indices) System.arraycopy(raw[i], 0, input, i * PipelineConfig.FEATURES_PER_FRAME, PipelineConfig.FEATURES_PER_FRAME)
        ex.logFrame("NORMALIZED frame 0", raw[0])
        val tNorm = SystemClock.elapsedRealtimeNanos()

        // ---- 5: quantize + run ----
        val m = model() // throws ModelMissingException after landmarks were already logged
        val out = m.run(input)
        val tEnd = SystemClock.elapsedRealtimeNanos()

        val totalMs = (tEnd - t0) / 1e6
        if (dumpTo != null && rawCopy != null) {
            try {
                val j = JSONObject()
                j.put("video", File(videoPath).name)
                j.put("frameCount", frameCount)
                j.put("indices", JSONArray(sampledIndices.toList()))
                j.put("jointNames", JSONArray(LandmarkExtractor.JOINT_NAMES))
                j.put("raw", JSONArray(rawCopy.map { f -> JSONArray(f.map { it.toDouble() }) }))
                j.put("input", JSONArray(input.map { it.toDouble() }))
                j.put("scores", JSONArray(out.scores.map { it.toDouble() }))
                j.put("predicted", out.classIndex)
                j.put("videoMode", PipelineConfig.useVideoMode)
                j.put("swapHandedness", PipelineConfig.swapHandedness)
                j.put("filterBodyVisibility", PipelineConfig.filterBodyVisibility)
                dumpTo.parentFile?.mkdirs()
                dumpTo.writeText(j.toString())
            } catch (e: Exception) {
                Log.w(TAG, "dump failed: $e")
            }
        }
        Log.i(TAG, ("Predicted class ${out.classIndex} in %.1f ms | frames+landmarks %.1f " +
            "(decode %.1f via $decoderName, mediapipe %.1f) | normalize %.1f | model %.1f").format(
            totalMs, (tExtract - t0) / 1e6, decodeNs[0] / 1e6, landmarkNs / 1e6,
            (tNorm - tExtract) / 1e6, (tEnd - tNorm) / 1e6))
        return mapOf(
            "classIndex" to out.classIndex,
            "confidence" to out.probabilities[out.classIndex].toDouble(),
            "probabilities" to out.probabilities.map { it.toDouble() },
            "inferenceMs" to totalMs,
            "modelPresent" to true,
            "isDummy" to false,
            "timings" to mapOf(
                "extractMs" to (tExtract - t0) / 1e6,         // wall: sampling + landmarks (overlapped)
                "decodeCpuMs" to decodeNs[0] / 1e6,              // sum of per-frame decode times
                "landmarkCpuMs" to landmarkNs / 1e6,          // sum of per-frame MediaPipe times
                "normalizeMs" to (tNorm - tExtract) / 1e6,
                "modelMs" to (tEnd - tNorm) / 1e6,            // quantize + interpreter
            ),
            "detections" to mapOf(
                "body" to bodyFrames, "hand0" to handFrames[0], "hand1" to handFrames[1],
            ),
        )
    }

    /** Debug: run only step 5 on assets/ref_input.json (already-normalized 32x108 input + label). */
    fun classifyRef(): Map<String, Any?> {
        if (!Assets.exists(context, PipelineConfig.ASSET_REF_INPUT)) {
            throw ModelMissingException("${PipelineConfig.ASSET_REF_INPUT} is not bundled.")
        }
        val json = JSONObject(Assets.readText(context, PipelineConfig.ASSET_REF_INPUT))
        val inputKey = listOf("input", "x", "data", "features").firstOrNull { json.has(it) }
            ?: throw IllegalArgumentException("ref_input.json needs an \"input\" array (32x108)")
        val values = ArrayList<Float>(3456)
        flatten(json.get(inputKey), values)
        val expected = PipelineConfig.NUM_FRAMES * PipelineConfig.FEATURES_PER_FRAME
        require(values.size == expected) { "ref_input.json \"$inputKey\" has ${values.size} numbers, expected $expected" }
        val label = listOf("label", "y", "true_label").firstOrNull { json.has(it) }?.let { json.get(it) }

        val m = model()
        val t0 = SystemClock.elapsedRealtimeNanos()
        val out = m.run(values.toFloatArray())
        val ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        Log.i(TAG, "REF input: predicted=${out.classIndex} label=$label scores=${out.scores.contentToString()}")

        return mapOf(
            "classIndex" to out.classIndex,
            "confidence" to out.probabilities[out.classIndex].toDouble(),
            "label" to when (label) {
                is Number -> label.toInt()
                null, JSONObject.NULL -> null
                else -> label.toString()
            },
            "modelMs" to ms,
            "scores" to out.scores.map { it.toDouble() },
        ) + m.describeQuantization()
    }

    /**
     * Debug benchmark: classifies every .mp4 in [dir] like the app does (fresh trackers
     * prepared between videos, off the clock) and logs per-video and average times.
     * Files named Gxx_*.mp4 are scored against class xx-1.
     * Trigger: adb shell am start -n com.example.gesture_app/.MainActivity --ez bench true
     */
    fun benchmark(dir: File) {
        val files = dir.listFiles { f -> f.extension.equals("mp4", true) }?.sortedBy { it.name }.orEmpty()
        if (files.isEmpty()) { Log.w(TAG, "BENCH: no .mp4 files in $dir"); return }
        extractorFresh = false // settings may have changed: rebuild trackers
        prepareForNextVideo()
        Log.i(TAG, "BENCH settings: swapHandedness=${PipelineConfig.swapHandedness} " +
            "useGpu=${PipelineConfig.useGpu} videoMode=${PipelineConfig.useVideoMode} " +
            "bodyVis=${PipelineConfig.filterBodyVisibility} -> delegate=${extractor?.delegate}")
        var sumMs = 0.0; var correct = 0; var scored = 0
        for (f in files) {
            prepareForNextVideo()
            val r = classify(f.absolutePath, dumpTo = File(File(dir, "out"), f.nameWithoutExtension + ".json"))
            val ms = r["inferenceMs"] as Double
            val pred = r["classIndex"] as Int
            val truth = Regex("^G(\\d{2})").find(f.name)?.groupValues?.get(1)?.toInt()?.minus(1)
            if (truth != null) { scored++; if (truth == pred) correct++ }
            sumMs += ms
            Log.i(TAG, "BENCH ${f.name}: pred=$pred true=$truth %.1f ms".format(ms))
        }
        prepareForNextVideo()
        Log.i(TAG, "BENCH SUMMARY: ${files.size} videos, avg %.1f ms, accuracy $correct/$scored".format(sumMs / files.size))
    }

    private fun flatten(v: Any?, out: MutableList<Float>) {
        when (v) {
            is JSONArray -> for (i in 0 until v.length()) flatten(v.get(i), out)
            is Number -> out.add(v.toFloat())
            else -> throw IllegalArgumentException("Non-numeric value in ref input: $v")
        }
    }

    override fun close() {
        decodeThread.shutdown()
        extractor?.close()
        model?.close()
    }
}
