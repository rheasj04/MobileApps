package com.example.gesture_app

import android.os.Handler
import android.os.Looper
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : FlutterActivity() {

    companion object {
        const val CHANNEL = "gesture_app/classifier"
    }

    /** All classifier work happens on this one thread (MediaPipe/TFLite objects are confined to it). */
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var classifier: GestureClassifier

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        classifier = GestureClassifier(applicationContext)
        worker.execute { classifier.warmUp() } // load models before the first video arrives

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "classify" -> {
                        val path = call.argument<String>("videoPath")
                        if (path.isNullOrBlank()) {
                            result.error("BAD_ARGS", "videoPath is required", null)
                            return@setMethodCallHandler
                        }
                        runOnWorker(result) { classifier.classify(path) }
                        // After the result is sent: build clean trackers for the next video (off the clock).
                        worker.execute { classifier.prepareForNextVideo() }
                    }
                    "classifyRef" -> runOnWorker(result) { classifier.classifyRef() }
                    else -> result.notImplemented()
                }
            }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        maybeBenchmark(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        maybeBenchmark(intent)
    }

    /**
     * Debug: `adb shell am start -n com.example.gesture_app/.MainActivity --ez bench true`
     * classifies every .mp4 in /sdcard/Android/data/com.example.gesture_app/files/bench/
     * and logs the times (logcat tag GesturePipeline, lines starting with BENCH).
     */
    private fun maybeBenchmark(intent: android.content.Intent?) {
        if (intent?.getBooleanExtra("bench", false) != true) return
        val dir = getExternalFilesDir("bench") ?: return
        // Optional overrides for experiments: --ez swap true|false  --ez gpu true|false
        val swap = if (intent.hasExtra("swap")) intent.getBooleanExtra("swap", false) else PipelineConfig.SWAP_HANDEDNESS
        val gpu = if (intent.hasExtra("gpu")) intent.getBooleanExtra("gpu", true) else PipelineConfig.USE_GPU
        val video = if (intent.hasExtra("video")) intent.getBooleanExtra("video", true) else PipelineConfig.USE_VIDEO_MODE
        val bodyVis = if (intent.hasExtra("bodyvis")) intent.getBooleanExtra("bodyvis", true) else PipelineConfig.FILTER_BODY_VISIBILITY
        worker.execute {
            PipelineConfig.swapHandedness = swap
            PipelineConfig.useGpu = gpu
            PipelineConfig.useVideoMode = video
            PipelineConfig.filterBodyVisibility = bodyVis
            try {
                classifier.benchmark(dir)
            } catch (e: Throwable) {
                android.util.Log.e("GesturePipeline", "BENCH failed", e)
            } finally {
                // Overrides are for this benchmark only: the app goes back to the code defaults.
                PipelineConfig.swapHandedness = PipelineConfig.SWAP_HANDEDNESS
                PipelineConfig.useGpu = PipelineConfig.USE_GPU
                PipelineConfig.useVideoMode = PipelineConfig.USE_VIDEO_MODE
                PipelineConfig.filterBodyVisibility = PipelineConfig.FILTER_BODY_VISIBILITY
                classifier.prepareForNextVideo(force = true)
            }
        }
    }

    private fun runOnWorker(result: MethodChannel.Result, block: () -> Any?) {
        worker.execute {
            try {
                val out = block()
                mainHandler.post { result.success(out) }
            } catch (e: ModelMissingException) {
                mainHandler.post { result.error("MODEL_MISSING", e.message, null) }
            } catch (e: IllegalArgumentException) {
                mainHandler.post { result.error("BAD_INPUT", e.message, null) }
            } catch (e: Throwable) {
                android.util.Log.e("GesturePipeline", "classify failed", e)
                mainHandler.post { result.error("CLASSIFY_FAILED", e.toString(), null) }
            }
        }
    }

    override fun onDestroy() {
        worker.execute { classifier.close() }
        worker.shutdown()
        super.onDestroy()
    }
}
