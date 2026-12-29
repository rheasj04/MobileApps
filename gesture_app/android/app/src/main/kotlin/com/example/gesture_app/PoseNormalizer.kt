package com.example.gesture_app

import kotlin.math.sqrt

/**
 * Line-by-line port of the training preprocessing in reference/:
 *   body_normalization.normalize_single_dict  ->  [normalizeBody]
 *   hand_normalization.normalize_single_dict  ->  [normalizeHands]
 *   SignPoseDataset: "pose_sequences - 0.5"   ->  [subtractHalf]
 * Applied in that order by [normalize]. Frames are [x0,y0,x1,y1,...] over 54 joints.
 * Math runs in Double (Python floats), stored back as Float (the float32 arrays).
 *
 * Quirks of the Python code that are reproduced on purpose:
 *  - Body: when a sequence is flagged invalid, Python returns `original_row`, which is the
 *    same dict as `row` and already modified in place. So the flag changes nothing: each
 *    frame is normalized or left raw on its own merits, and that is what is ported.
 *  - Body: a frame with no shoulders and no neck/nose reuses the previous frame's box,
 *    or stays raw if there is none yet. A degenerate box (zero width/height) leaves the frame raw.
 *  - Body y is (y - end_y) / (start_y - end_y); hand y is (y - start_y) / (end_y - start_y).
 *  - Hands: x and y "present" values are filtered independently (x != 0, y != 0).
 *  - The -0.5 shift applies to every value, so missing joints (0,0) become (-0.5,-0.5).
 */
object PoseNormalizer {

    // Body joint slots (BODY_IDENTIFIERS order)
    private const val NOSE = 0
    private const val NECK = 1
    private const val LEFT_EYE = 3
    private const val RIGHT_SHOULDER = 6
    private const val LEFT_SHOULDER = 7
    private const val NUM_BODY = 12
    private const val HAND_JOINTS = 21

    fun normalize(frames: Array<FloatArray>) {
        normalizeBody(frames)
        normalizeHands(frames)
        subtractHalf(frames)
    }

    fun normalizeBody(frames: Array<FloatArray>) {
        var lastStart: DoubleArray? = null
        var lastEnd: DoubleArray? = null

        for (f in frames) {
            fun x(j: Int) = f[2 * j].toDouble()
            fun y(j: Int) = f[2 * j + 1].toDouble()

            val start: DoubleArray
            val end: DoubleArray
            if ((x(LEFT_SHOULDER) == 0.0 || x(RIGHT_SHOULDER) == 0.0) && (x(NECK) == 0.0 || x(NOSE) == 0.0)) {
                if (lastStart == null || lastEnd == null) continue // Python: valid_sequence=False; continue
                start = lastStart
                end = lastEnd
            } else {
                val headMetric = if (x(LEFT_SHOULDER) != 0.0 && x(RIGHT_SHOULDER) != 0.0) {
                    dist(x(LEFT_SHOULDER), y(LEFT_SHOULDER), x(RIGHT_SHOULDER), y(RIGHT_SHOULDER))
                } else {
                    dist(x(NECK), y(NECK), x(NOSE), y(NOSE))
                }
                start = doubleArrayOf(x(NECK) - 3 * headMetric, y(LEFT_EYE) + headMetric)
                end = doubleArrayOf(x(NECK) + 3 * headMetric, start[1] - 6 * headMetric)
                lastStart = start
                lastEnd = end
            }

            // Clamp in place (in Python this also mutates last_starting_point/last_ending_point).
            if (start[0] < 0) start[0] = 0.0
            if (start[1] < 0) start[1] = 0.0
            if (end[0] < 0) end[0] = 0.0
            if (end[1] < 0) end[1] = 0.0

            for (j in 0 until NUM_BODY) {
                if (x(j) == 0.0) continue
                if ((end[0] - start[0]) == 0.0 || (start[1] - end[1]) == 0.0) break // "Problematic normalization"
                val nx = (x(j) - start[0]) / (end[0] - start[0])
                val ny = (y(j) - end[1]) / (start[1] - end[1])
                f[2 * j] = nx.toFloat()
                f[2 * j + 1] = ny.toFloat()
            }
        }
    }

    fun normalizeHands(frames: Array<FloatArray>) {
        for (hand in 0..1) {
            val base = NUM_BODY + HAND_JOINTS * hand
            for (f in frames) {
                fun x(j: Int) = f[2 * (base + j)].toDouble()
                fun y(j: Int) = f[2 * (base + j) + 1].toDouble()

                var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE; var nX = 0
                var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE; var nY = 0
                for (j in 0 until HAND_JOINTS) {
                    val xv = x(j); val yv = y(j)
                    if (xv != 0.0) { nX++; if (xv < minX) minX = xv; if (xv > maxX) maxX = xv }
                    if (yv != 0.0) { nY++; if (yv < minY) minY = yv; if (yv > maxY) maxY = yv }
                }
                if (nX == 0 || nY == 0) continue

                val width = maxX - minX
                val height = maxY - minY
                val deltaX: Double
                val deltaY: Double
                if (width > height) {
                    deltaX = 0.1 * width
                    deltaY = deltaX + ((width - height) / 2)
                } else {
                    deltaY = 0.1 * height
                    deltaX = deltaY + ((height - width) / 2)
                }
                val sx = minX - deltaX
                val sy = minY - deltaY
                val ex = maxX + deltaX
                val ey = maxY + deltaY

                for (j in 0 until HAND_JOINTS) {
                    if (x(j) == 0.0 || (ex - sx) == 0.0 || (sy - ey) == 0.0) continue
                    val nx = (x(j) - sx) / (ex - sx)
                    val ny = (y(j) - sy) / (ey - sy)
                    f[2 * (base + j)] = nx.toFloat()
                    f[2 * (base + j) + 1] = ny.toFloat()
                }
            }
        }
    }

    fun subtractHalf(frames: Array<FloatArray>) {
        for (f in frames) for (i in f.indices) f[i] = f[i] - 0.5f
    }

    private fun dist(ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = ax - bx
        val dy = ay - by
        return sqrt(dx * dx + dy * dy)
    }
}
