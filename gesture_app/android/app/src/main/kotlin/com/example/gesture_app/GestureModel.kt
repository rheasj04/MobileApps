package com.example.gesture_app

import android.content.Context
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.round

/**
 * gesture_int8.tflite wrapper. Input quantization params are read from the
 * interpreter's input tensor at runtime: q = round(x / scale) + zeroPoint, clamped to int8.
 */
class GestureModel(context: Context) : AutoCloseable {

    class Output(
        val classIndex: Int,
        val scores: FloatArray,        // dequantized raw outputs
        val probabilities: FloatArray, // scores if they already look like probabilities, else softmax(scores)
    )

    private val interpreter: Interpreter
    private val inputType: DataType
    private val inputScale: Float
    private val inputZeroPoint: Int
    private val outputType: DataType
    private val outputScale: Float
    private val outputZeroPoint: Int
    private val inputBuffer: ByteBuffer
    private val outputBuffer: ByteBuffer
    private val numOutputs: Int

    init {
        val model = Assets.readDirectBuffer(context, PipelineConfig.ASSET_GESTURE_MODEL)
        interpreter = Interpreter(model, Interpreter.Options().setNumThreads(4))

        val inT = interpreter.getInputTensor(0)
        val outT = interpreter.getOutputTensor(0)
        inputType = inT.dataType()
        inputScale = inT.quantizationParams().scale
        inputZeroPoint = inT.quantizationParams().zeroPoint
        outputType = outT.dataType()
        outputScale = outT.quantizationParams().scale
        outputZeroPoint = outT.quantizationParams().zeroPoint
        numOutputs = outT.numElements()

        val expected = PipelineConfig.NUM_FRAMES * PipelineConfig.FEATURES_PER_FRAME
        require(inT.numElements() == expected) {
            "Model input has ${inT.numElements()} elements (shape ${inT.shape().contentToString()}), expected $expected (1x32x108)"
        }
        if (inputType == DataType.INT8 || inputType == DataType.UINT8) {
            require(inputScale > 0f) { "Quantized input tensor has no scale" }
        }
        inputBuffer = ByteBuffer.allocateDirect(inT.numBytes()).order(ByteOrder.nativeOrder())
        outputBuffer = ByteBuffer.allocateDirect(outT.numBytes()).order(ByteOrder.nativeOrder())

        Log.i(TAG, "Model loaded: input ${inT.shape().contentToString()} $inputType " +
            "scale=$inputScale zp=$inputZeroPoint | output ${outT.shape().contentToString()} $outputType " +
            "scale=$outputScale zp=$outputZeroPoint")
    }

    fun describeQuantization(): Map<String, Any> = mapOf(
        "inputType" to inputType.toString(),
        "inputScale" to inputScale.toDouble(),
        "inputZeroPoint" to inputZeroPoint,
        "outputType" to outputType.toString(),
    )

    /** [input] = 32*108 floats, already normalized (model space). */
    fun run(input: FloatArray): Output {
        inputBuffer.rewind()
        when (inputType) {
            DataType.INT8 -> for (v in input) {
                val q = round(v / inputScale.toDouble()).toInt() + inputZeroPoint
                inputBuffer.put(q.coerceIn(-128, 127).toByte())
            }
            DataType.UINT8 -> for (v in input) {
                val q = round(v / inputScale.toDouble()).toInt() + inputZeroPoint
                inputBuffer.put(q.coerceIn(0, 255).toByte())
            }
            DataType.FLOAT32 -> for (v in input) inputBuffer.putFloat(v)
            else -> throw IllegalStateException("Unsupported input type $inputType")
        }
        inputBuffer.rewind()
        outputBuffer.rewind()
        interpreter.run(inputBuffer, outputBuffer)
        outputBuffer.rewind()

        val scores = FloatArray(numOutputs) {
            when (outputType) {
                DataType.INT8 -> (outputBuffer.get().toInt() - outputZeroPoint) * outputScale
                DataType.UINT8 -> ((outputBuffer.get().toInt() and 0xFF) - outputZeroPoint) * outputScale
                DataType.FLOAT32 -> outputBuffer.getFloat()
                else -> throw IllegalStateException("Unsupported output type $outputType")
            }
        }
        val argmax = scores.indices.maxBy { scores[it] }

        val looksLikeProbs = scores.all { it in -1e-3f..1.001f } && kotlin.math.abs(scores.sum() - 1f) < 0.05f
        val probs = if (looksLikeProbs) scores.copyOf() else softmax(scores)
        return Output(argmax, scores, probs)
    }

    private fun softmax(x: FloatArray): FloatArray {
        val m = x.max()
        val e = DoubleArray(x.size) { exp((x[it] - m).toDouble()) }
        val s = e.sum()
        return FloatArray(x.size) { (e[it] / s).toFloat() }
    }

    override fun close() = interpreter.close()

    companion object {
        private const val TAG = "GesturePipeline"
    }
}
