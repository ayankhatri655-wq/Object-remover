package com.ayan.objectremover.inpaint

import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Pure-Kotlin multi-scale harmonic diffusion inpainting engine.
 * Works 100% offline with zero external model files, serving as an immediate
 * built-in engine when no ONNX model is loaded yet.
 */
class FastLocalInpaintingEngine : InpaintingEngine {

    override val engineType: EngineType = EngineType.FAST_LOCAL
    override val displayName: String = "Fast Local (Built-in)"

    override suspend fun inpaint(
        source: Bitmap,
        mask: Bitmap,
        onProgress: (Float) -> Unit
    ): Bitmap = withContext(Dispatchers.Default) {
        CropAndBlendHelper.processCropAndBlend(
            source = source,
            maskBitmap = mask,
            modelInputSize = 512,
            dilationRadius = 5,
            featherRadius = 8,
            onProgress = onProgress
        ) { cropSource, dilatedMask ->
            inpaintPatchMultiScale(cropSource, dilatedMask)
        }
    }

    private fun inpaintPatchMultiScale(cropSource: Bitmap, mask: BooleanArray): Bitmap {
        val size = cropSource.width
        val pixels = IntArray(size * size)
        cropSource.getPixels(pixels, 0, size, 0, 0, size, size)

        val r = FloatArray(size * size) { Color.red(pixels[it]).toFloat() }
        val g = FloatArray(size * size) { Color.green(pixels[it]).toFloat() }
        val b = FloatArray(size * size) { Color.blue(pixels[it]).toFloat() }

        solvePyramidLevel(r, g, b, mask, size, iterations = 24)

        val outPixels = IntArray(size * size)
        for (i in outPixels.indices) {
            outPixels[i] = Color.rgb(
                r[i].roundToInt().coerceIn(0, 255),
                g[i].roundToInt().coerceIn(0, 255),
                b[i].roundToInt().coerceIn(0, 255)
            )
        }
        return Bitmap.createBitmap(outPixels, size, size, Bitmap.Config.ARGB_8888)
    }

    private fun solvePyramidLevel(
        r: FloatArray,
        g: FloatArray,
        b: FloatArray,
        mask: BooleanArray,
        size: Int,
        iterations: Int
    ) {
        if (size <= 32) {
            initializeFromNeighbors(r, g, b, mask, size)
            relax(r, g, b, mask, size, iterations * 2)
            return
        }

        val half = size / 2
        val subMask = BooleanArray(half * half)
        val subR = FloatArray(half * half)
        val subG = FloatArray(half * half)
        val subB = FloatArray(half * half)

        for (y in 0 until half) {
            for (x in 0 until half) {
                var rSum = 0f
                var gSum = 0f
                var bSum = 0f
                var knownCount = 0
                for (dy in 0..1) {
                    for (dx in 0..1) {
                        val idx = (y * 2 + dy) * size + (x * 2 + dx)
                        if (!mask[idx]) {
                            rSum += r[idx]
                            gSum += g[idx]
                            bSum += b[idx]
                            knownCount++
                        }
                    }
                }
                val dstIdx = y * half + x
                if (knownCount > 0) {
                    subMask[dstIdx] = false
                    subR[dstIdx] = rSum / knownCount
                    subG[dstIdx] = gSum / knownCount
                    subB[dstIdx] = bSum / knownCount
                } else {
                    subMask[dstIdx] = true
                }
            }
        }

        solvePyramidLevel(subR, subG, subB, subMask, half, iterations)

        // Upsample coarse solution into masked pixels at current scale
        for (y in 0 until size) {
            val sy = (y / 2).coerceAtMost(half - 1)
            for (x in 0 until size) {
                val idx = y * size + x
                if (mask[idx]) {
                    val sx = (x / 2).coerceAtMost(half - 1)
                    val sIdx = sy * half + sx
                    r[idx] = subR[sIdx]
                    g[idx] = subG[sIdx]
                    b[idx] = subB[sIdx]
                }
            }
        }

        relax(r, g, b, mask, size, iterations)
    }

    private fun initializeFromNeighbors(
        r: FloatArray,
        g: FloatArray,
        b: FloatArray,
        mask: BooleanArray,
        size: Int
    ) {
        var rAvg = 0f
        var gAvg = 0f
        var bAvg = 0f
        var count = 0
        for (i in mask.indices) {
            if (!mask[i]) {
                rAvg += r[i]
                gAvg += g[i]
                bAvg += b[i]
                count++
            }
        }
        if (count > 0) {
            rAvg /= count
            gAvg /= count
            bAvg /= count
        } else {
            rAvg = 128f
            gAvg = 128f
            bAvg = 128f
        }
        for (i in mask.indices) {
            if (mask[i]) {
                r[i] = rAvg
                g[i] = gAvg
                b[i] = bAvg
            }
        }
    }

    private fun relax(
        r: FloatArray,
        g: FloatArray,
        b: FloatArray,
        mask: BooleanArray,
        size: Int,
        iterations: Int
    ) {
        val omega = 1.65f // SOR over-relaxation for faster convergence
        repeat(iterations) {
            for (y in 1 until size - 1) {
                val row = y * size
                for (x in 1 until size - 1) {
                    val idx = row + x
                    if (!mask[idx]) continue

                    val avgR = (r[idx - 1] + r[idx + 1] + r[idx - size] + r[idx + size]) * 0.25f
                    val avgG = (g[idx - 1] + g[idx + 1] + g[idx - size] + g[idx + size]) * 0.25f
                    val avgB = (b[idx - 1] + b[idx + 1] + b[idx - size] + b[idx + size]) * 0.25f

                    r[idx] = (r[idx] + omega * (avgR - r[idx])).coerceIn(0f, 255f)
                    g[idx] = (g[idx] + omega * (avgG - g[idx])).coerceIn(0f, 255f)
                    b[idx] = (b[idx] + omega * (avgB - b[idx])).coerceIn(0f, 255f)
                }
            }
        }
    }
}
