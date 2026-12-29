package com.example.gesture_app

/** Everything you may want to tweak in the on-device pipeline, in one place. */
object PipelineConfig {

    /**
     * MediaPipe's handedness label may be mirrored relative to the dataset's _0/_1.
     *   false: MediaPipe "Left"  -> hand _0, "Right" -> hand _1
     *   true:  MediaPipe "Left"  -> hand _1, "Right" -> hand _0
     * Flip this if the logged hand joints land in the wrong slot vs the dataset CSV.
     */
    const val SWAP_HANDEDNESS = false

    /** Run MediaPipe Pose/Hand on the GPU (falls back to CPU if the GPU delegate fails). */
    const val USE_GPU = true

    // Runtime copies of the two flags above. The adb benchmark can override them
    // (--ez swap true/false, --ez gpu true/false) without rebuilding; the app itself uses the defaults.
    @Volatile var swapHandedness = SWAP_HANDEDNESS
    @Volatile var useGpu = USE_GPU

    /** MediaPipe running mode: VIDEO (tracking, default) or IMAGE (detect every frame). Bench: --ez video false. */
    const val USE_VIDEO_MODE = true
    @Volatile var useVideoMode = USE_VIDEO_MODE

    /**
     * Zero BODY joints whose pose visibility/presence < MIN_VISIBILITY. Hands always use the rule.
     * Off: the training data keeps low-visibility elbows/wrists (assets/ref_input.json has no
     * missing body joints), and on the 10 sample videos accuracy was 3/10 with this filter on
     * vs 9/10 with it off (tool/bench.ps1, 2026-11-25). Bench override: --ez bodyvis true|false.
     */
    const val FILTER_BODY_VISIBILITY = false
    @Volatile var filterBodyVisibility = FILTER_BODY_VISIBILITY

    /** Frames sampled per video = model time steps. */
    const val NUM_FRAMES = 32

    /** 12 body + 21 hand_0 + 21 hand_1. */
    const val NUM_JOINTS = 54
    const val FEATURES_PER_FRAME = NUM_JOINTS * 2 // 108

    const val NUM_CLASSES = 10

    /** Joints with visibility/presence below this are set to (0,0). */
    const val MIN_VISIBILITY = 0.2f

    /** Decoded frames larger than this (long side, px) are downscaled before MediaPipe. */
    const val MAX_FRAME_SIDE = 1280

    /** How many frames' raw joints to log (tag "GesturePipeline") for comparison with the CSV. */
    const val LOG_FIRST_FRAMES = 3

    const val ASSET_GESTURE_MODEL = "assets/gesture_int8.tflite"
    const val ASSET_POSE_MODEL = "assets/pose_landmarker_full.task"
    const val ASSET_HAND_MODEL = "assets/hand_landmarker.task"
    const val ASSET_REF_INPUT = "assets/ref_input.json"
}
