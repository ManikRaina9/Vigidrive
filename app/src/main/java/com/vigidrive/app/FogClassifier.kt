package com.vigidrive.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.exp

data class FogResult(val label: String, val confidence: Float, val probabilities: FloatArray)

/**
 * EfficientNet-B0 fog classifier, exactly matching training preprocessing:
 * RGB, squash-resize to 224x224 (no centre crop), pixel/255,
 * ImageNet mean/std, NCHW. Class order from checkpoint:
 * 0 = dense_fog, 1 = light_fog, 2 = no_fog.
 *
 * Optimised session (same FP32 model, same maths):
 * - graph optimisation ALL, 4 intra-op threads, 1 inter-op thread
 * - XNNPACK execution provider when available (it is compiled into
 *   ONNX Runtime Android 1.32), with automatic fallback to plain CPU
 * - reused pixel/input buffers and scaled bitmap: no per-frame GC churn
 * - one warm-up run at load so the first real frame is not the slow one
 */
class FogClassifier(context: Context) {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    // Reused every frame (classify is called from one executor thread;
    // synchronized anyway so gallery + live can never interleave buffers).
    private val scaled: Bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(scaled)
    private val dstRect = Rect(0, 0, SIZE, SIZE)
    private val pixels = IntArray(SIZE * SIZE)
    private val input = FloatArray(3 * SIZE * SIZE)
    private val shape = longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())

    init {
        val modelBytes = context.assets.open("fog_model.onnx").use { it.readBytes() }
        session = try {
            env.createSession(modelBytes, options(withXnnpack = true))
        } catch (e: Exception) {
            // XNNPACK unavailable/rejected on this device: plain CPU session.
            env.createSession(modelBytes, options(withXnnpack = false))
        }
        warmUp()
    }

    private fun options(withXnnpack: Boolean): OrtSession.SessionOptions {
        val opts = OrtSession.SessionOptions()
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        opts.setIntraOpNumThreads(4)
        opts.setInterOpNumThreads(1)
        opts.setMemoryPatternOptimization(true)
        opts.setCPUArenaAllocator(true)
        if (withXnnpack) {
            // XNNPACK runs its own thread pool for the nodes it takes.
            opts.addXnnpack(mapOf("intra_op_num_threads" to "4"))
        }
        return opts
    }

    private fun warmUp() {
        try {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(3 * SIZE * SIZE)), shape).use { t ->
                session.run(mapOf("input" to t)).use { }
            }
        } catch (_: Exception) { /* warm-up only; real frames still work */ }
    }

    @Synchronized
    fun classify(bitmap: Bitmap): FogResult {
        // Squash-resize into the reused bitmap (same as createScaledBitmap).
        canvas.drawBitmap(bitmap, null, dstRect, null)
        scaled.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)

        val plane = SIZE * SIZE
        val inv255 = 1f / 255f
        for (i in pixels.indices) {
            val p = pixels[i]
            input[i] = (((p shr 16) and 0xFF) * inv255 - MEAN[0]) / STD[0]
            input[plane + i] = (((p shr 8) and 0xFF) * inv255 - MEAN[1]) / STD[1]
            input[2 * plane + i] = ((p and 0xFF) * inv255 - MEAN[2]) / STD[2]
        }

        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape)
        tensor.use {
            session.run(mapOf("input" to tensor)).use { results ->
                @Suppress("UNCHECKED_CAST")
                val logits = (results[0].value as Array<FloatArray>)[0]
                val probs = softmax(logits)
                val best = probs.indices.maxByOrNull { probs[it] } ?: 0
                return FogResult(CLASSES[best], probs[best], probs)
            }
        }
    }

    private fun softmax(logits: FloatArray): FloatArray {
        val max = logits.maxOrNull() ?: 0f
        val exps = FloatArray(logits.size) { exp((logits[it] - max).toDouble()).toFloat() }
        val sum = exps.sum()
        return FloatArray(logits.size) { exps[it] / sum }
    }

    companion object {
        const val SIZE = 224
        val CLASSES = arrayOf("dense_fog", "light_fog", "no_fog")
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    }
}
