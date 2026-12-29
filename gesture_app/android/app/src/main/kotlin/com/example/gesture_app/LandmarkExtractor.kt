package com.example.gesture_app

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Turns one frame into 54 raw joints = 108 floats [x0,y0,x1,y1,...] in the dataset order:
 *   0..11  body  [nose, neck, rightEye, leftEye, rightEar, leftEar,
 *                 rightShoulder, leftShoulder, rightElbow, leftElbow, rightWrist, leftWrist]
 *   12..32 hand _0 (left)   21 joints in HAND_IDENTIFIERS order
 *   33..53 hand _1 (right)  21 joints in HAND_IDENTIFIERS order
 * Missing or low-visibility joints are (0,0); everything else is clipped to [0,1].
 *
 * Runs MediaPipe in VIDEO (tracking) mode, like Holistic does on video. Tracking state
 * carries from frame to frame, so create a new instance for every video.
 */
class LandmarkExtractor(context: Context) : AutoCloseable {

    companion object {
        private const val TAG = "GesturePipeline"
        private const val FRAME_STEP_MS = 33L

        /** MediaPipe Pose indices for the 12 body joints (neck = midpoint of 11 and 12, handled separately). */
        private const val NOSE = 0
        private const val R_EYE = 5
        private const val L_EYE = 2
        private const val R_EAR = 8
        private const val L_EAR = 7
        private const val L_SHOULDER = 11
        private const val R_SHOULDER = 12
        private const val L_ELBOW = 13
        private const val R_ELBOW = 14
        private const val L_WRIST = 15
        private const val R_WRIST = 16

        /** MediaPipe hand landmark index for each of the dataset's 21 HAND_IDENTIFIERS. */
        val HAND_ORDER = intArrayOf(0, 8, 7, 6, 5, 12, 11, 10, 9, 16, 15, 14, 13, 20, 19, 18, 17, 4, 3, 2, 1)

        val BODY_NAMES = listOf(
            "nose", "neck", "rightEye", "leftEye", "rightEar", "leftEar",
            "rightShoulder", "leftShoulder", "rightElbow", "leftElbow", "rightWrist", "leftWrist",
        )
        val HAND_NAMES = listOf(
            "wrist", "indexTip", "indexDIP", "indexPIP", "indexMCP", "middleTip", "middleDIP",
            "middlePIP", "middleMCP", "ringTip", "ringDIP", "ringPIP", "ringMCP", "littleTip",
            "littleDIP", "littlePIP", "littleMCP", "thumbTip", "thumbIP", "thumbMP", "thumbCMC",
        )
        /** .task bytes are read from the APK once and reused for every fresh extractor. */
        private val modelBytes = HashMap<String, ByteArray>()

        @Synchronized
        private fun modelBuffer(context: Context, asset: String): java.nio.ByteBuffer {
            val bytes = modelBytes.getOrPut(asset) { Assets.readBytes(context, asset) }
            return java.nio.ByteBuffer.allocateDirect(bytes.size)
                .order(java.nio.ByteOrder.nativeOrder()).put(bytes).apply { rewind() }
        }

        val JOINT_NAMES: List<String> =
            BODY_NAMES + HAND_NAMES.map { it + "_0" } + HAND_NAMES.map { it + "_1" }
    }

    /** Running mode fixed at construction (from PipelineConfig.useVideoMode). */
    private val videoMode = PipelineConfig.useVideoMode
    private val mode get() = if (videoMode) RunningMode.VIDEO else RunningMode.IMAGE

    /** Delegate actually in use ("GPU" or "CPU"); GPU falls back to CPU if it cannot be created. */
    val delegate: String

    private val pose: PoseLandmarker
    private val hands: HandLandmarker

    init {
        var created: Pair<PoseLandmarker, HandLandmarker>? = null
        var used = "CPU"
        if (PipelineConfig.useGpu) {
            created = try {
                build(context, Delegate.GPU).also { used = "GPU" }
            } catch (e: Throwable) {
                Log.w(TAG, "MediaPipe GPU delegate unavailable, using CPU: $e")
                null
            }
        }
        val (p, h) = created ?: build(context, Delegate.CPU)
        pose = p
        hands = h
        delegate = used
    }

    private fun build(context: Context, d: Delegate): Pair<PoseLandmarker, HandLandmarker> {
        val pose = PoseLandmarker.createFromOptions(
            context,
            PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(
                    BaseOptions.builder()
                        .setModelAssetBuffer(modelBuffer(context, PipelineConfig.ASSET_POSE_MODEL))
                        .setDelegate(d)
                        .build()
                )
                .setRunningMode(mode)
                .setNumPoses(1)
                .build()
        )
        val hands = try {
            HandLandmarker.createFromOptions(
                context,
                HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(
                        BaseOptions.builder()
                            .setModelAssetBuffer(modelBuffer(context, PipelineConfig.ASSET_HAND_MODEL))
                            .setDelegate(d)
                            .build()
                    )
                    .setRunningMode(mode)
                    .setNumHands(2)
                    .build()
            )
        } catch (e: Throwable) {
            pose.close()
            throw e
        }
        return pose to hands
    }

    /** Monotonic timestamp fed to detectForVideo. Use a fresh extractor per video. */
    private var nextTimestampMs = 0L

    /** Hand detection runs on its own thread in parallel with pose detection. */
    private val handThread: ExecutorService = Executors.newSingleThreadExecutor()

    fun extract(bitmap: Bitmap): FloatArray {
        val image = BitmapImageBuilder(bitmap).build()
        val out = FloatArray(PipelineConfig.FEATURES_PER_FRAME) // zeros = missing

        // VIDEO mode: landmarks from the previous frame seed the next one, so the (slow)
        // pose/palm detectors only run when tracking is lost. Timestamps must increase.
        val ts = nextTimestampMs
        nextTimestampMs += FRAME_STEP_MS
        val handFuture = handThread.submit(Callable {
            if (videoMode) hands.detectForVideo(image, ts) else hands.detect(image)
        })
        val poseResult = if (videoMode) pose.detectForVideo(image, ts) else pose.detect(image)
        val handResult = handFuture.get()

        // ---- body (12 joints) ----
        val body = poseResult.landmarks().firstOrNull()
        if (body != null && body.size > R_WRIST) {
            val filterBody = PipelineConfig.filterBodyVisibility
            fun put(slot: Int, lm: NormalizedLandmark) {
                if (filterBody && !visible(lm)) return
                out[slot * 2] = lm.x().coerceIn(0f, 1f)
                out[slot * 2 + 1] = lm.y().coerceIn(0f, 1f)
            }
            put(0, body[NOSE])
            // neck = midpoint of the two shoulders (only if both are visible)
            val ls = body[L_SHOULDER]
            val rs = body[R_SHOULDER]
            if (!filterBody || (visible(ls) && visible(rs))) {
                out[2] = ((ls.x() + rs.x()) / 2f).coerceIn(0f, 1f)
                out[3] = ((ls.y() + rs.y()) / 2f).coerceIn(0f, 1f)
            }
            put(2, body[R_EYE])
            put(3, body[L_EYE])
            put(4, body[R_EAR])
            put(5, body[L_EAR])
            put(6, body[R_SHOULDER])
            put(7, body[L_SHOULDER])
            put(8, body[R_ELBOW])
            put(9, body[L_ELBOW])
            put(10, body[R_WRIST])
            put(11, body[L_WRIST])
        }

        // ---- hands (21 + 21 joints) ----
        val handLms = handResult.landmarks()
        val handedness = handResult.handedness()
        val slotScore = floatArrayOf(-1f, -1f)
        val slotHand = arrayOfNulls<List<NormalizedLandmark>>(2)
        for (i in handLms.indices) {
            val cat = handedness.getOrNull(i)?.firstOrNull() ?: continue
            var slot = if (cat.categoryName().equals("Left", ignoreCase = true)) 0 else 1
            if (PipelineConfig.swapHandedness) slot = 1 - slot
            val score = cat.score()
            when {
                slotHand[slot] == null || score > slotScore[slot] -> {
                    // If we displace a hand, move it to the other slot when that one is free.
                    val displaced = slotHand[slot]
                    if (displaced != null && slotHand[1 - slot] == null) {
                        slotHand[1 - slot] = displaced; slotScore[1 - slot] = slotScore[slot]
                    }
                    slotHand[slot] = handLms[i]; slotScore[slot] = score
                }
                slotHand[1 - slot] == null -> {
                    // Two hands got the same label: the weaker one takes the free slot.
                    slotHand[1 - slot] = handLms[i]; slotScore[1 - slot] = score
                }
            }
        }
        for (h in 0..1) {
            val lms = slotHand[h] ?: continue
            val base = 12 + 21 * h
            for (j in 0 until 21) {
                val lm = lms.getOrNull(HAND_ORDER[j]) ?: continue
                if (!visible(lm)) continue
                out[(base + j) * 2] = lm.x().coerceIn(0f, 1f)
                out[(base + j) * 2 + 1] = lm.y().coerceIn(0f, 1f)
            }
        }
        return out
    }

    /** visibility/presence < 0.2 means missing. Hand landmarks usually carry neither, so they count as visible. */
    private fun visible(lm: NormalizedLandmark): Boolean {
        val v = lm.visibility().orElse(1f)
        val p = lm.presence().orElse(1f)
        return v >= PipelineConfig.MIN_VISIBILITY && p >= PipelineConfig.MIN_VISIBILITY
    }

    /** Logs one frame's raw joints as name=(x,y), names as in the dataset after _left_->_0_, _right_->_1_. */
    fun logFrame(label: String, joints: FloatArray) {
        val sb = StringBuilder(label).append(": ")
        for (j in 0 until PipelineConfig.NUM_JOINTS) {
            sb.append(JOINT_NAMES[j]).append("=(")
                .append("%.4f".format(joints[2 * j])).append(',')
                .append("%.4f".format(joints[2 * j + 1])).append(") ")
        }
        // logcat truncates long lines; split into chunks
        sb.toString().chunked(3000).forEachIndexed { i, part ->
            Log.i(TAG, if (i == 0) part else "  …$part")
        }
    }

    override fun close() {
        handThread.shutdown()
        pose.close()
        hands.close()
    }
}
