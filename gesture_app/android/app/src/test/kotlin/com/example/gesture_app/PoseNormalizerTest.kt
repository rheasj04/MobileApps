package com.example.gesture_app

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.abs

/**
 * Checks the Kotlin port against outputs produced by reference/body_normalization.py and
 * reference/hand_normalization.py (normalize_single_dict, then -0.5).
 * Fixture: src/test/resources/norm_fixture.json, 12 cases incl. missing joints, missing hands,
 * frames without shoulders/neck (skip + reuse last box), degenerate boxes, empty video.
 */
class PoseNormalizerTest {

    private fun rows(a: JSONArray): Array<FloatArray> = Array(a.length()) { i ->
        val r = a.getJSONArray(i)
        FloatArray(r.length()) { j -> r.getDouble(j).toFloat() }
    }

    @Test
    fun matchesPythonReference() {
        val text = javaClass.classLoader!!.getResource("norm_fixture.json")!!.readText()
        val cases = JSONArray(text)
        var worst = 0f
        for (c in 0 until cases.length()) {
            val case = cases.getJSONObject(c)
            val frames = rows(case.getJSONArray("input"))
            val expected = rows(case.getJSONArray("expected"))
            PoseNormalizer.normalize(frames)
            for (f in frames.indices) for (k in frames[f].indices) {
                val d = abs(frames[f][k] - expected[f][k])
                if (d > worst) worst = d
                assertEquals("case $c frame $f value $k (joint ${k / 2})", expected[f][k], frames[f][k], 1e-5f)
            }
        }
        println("PoseNormalizer max abs diff vs Python: $worst over ${cases.length()} cases")
    }
}
