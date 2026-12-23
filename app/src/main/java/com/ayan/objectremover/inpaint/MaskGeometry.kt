package com.ayan.objectremover.inpaint

import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin geometry and mask-processing helpers for crop-and-blend inpainting.
 */
object MaskGeometry {

    data class CropBounds(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int
    ) {
        val right: Int get() = left + width
        val bottom: Int get() = top + height
    }

    /**
     * Computes a square-ish context-padded bounding box around all true pixels in [mask].
     * Returns null if the mask is completely empty.
     */
    fun computeCropBounds(
        mask: BooleanArray,
        imageWidth: Int,
        imageHeight: Int,
        minCropSize: Int = 512,
        paddingRatio: Float = 0.45f
    ): CropBounds? {
        if (mask.size != imageWidth * imageHeight || imageWidth <= 0 || imageHeight <= 0) {
            return null
        }

        var minX = imageWidth
        var minY = imageHeight
        var maxX = -1
        var maxY = -1

        for (y in 0 until imageHeight) {
            val rowOffset = y * imageWidth
            for (x in 0 until imageWidth) {
                if (mask[rowOffset + x]) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        if (maxX < minX || maxY < minY) return null

        val maskW = maxX - minX + 1
        val maskH = maxY - minY + 1
        val padX = (maskW * paddingRatio).toInt().coerceAtLeast(32)
        val padY = (maskH * paddingRatio).toInt().coerceAtLeast(32)

        val targetSize = max(
            min(minCropSize, max(imageWidth, imageHeight)),
            max(maskW + padX * 2, maskH + padY * 2)
        )

        val cropW = min(targetSize, imageWidth)
        val cropH = min(targetSize, imageHeight)

        val centerX = (minX + maxX) / 2
        val centerY = (minY + maxY) / 2

        val left = (centerX - cropW / 2).coerceIn(0, imageWidth - cropW)
        val top = (centerY - cropH / 2).coerceIn(0, imageHeight - cropH)

        return CropBounds(left = left, top = top, width = cropW, height = cropH)
    }

    /**
     * Dilates a boolean mask by [radius] pixels using a fast separable Chebyshev box pass.
     */
    fun dilateMask(
        mask: BooleanArray,
        width: Int,
        height: Int,
        radius: Int
    ): BooleanArray {
        if (radius <= 0) return mask.copyOf()

        val horizontal = BooleanArray(mask.size)
        for (y in 0 until height) {
            val row = y * width
            var count = 0
            for (x in 0 until min(radius + 1, width)) {
                if (mask[row + x]) count++
            }
            for (x in 0 until width) {
                if (count > 0) horizontal[row + x] = true
                val removeX = x - radius
                if (removeX >= 0 && mask[row + removeX]) count--
                val addX = x + radius + 1
                if (addX < width && mask[row + addX]) count++
            }
        }

        val result = BooleanArray(mask.size)
        for (x in 0 until width) {
            var count = 0
            for (y in 0 until min(radius + 1, height)) {
                if (horizontal[y * width + x]) count++
            }
            for (y in 0 until height) {
                if (count > 0) result[y * width + x] = true
                val removeY = y - radius
                if (removeY >= 0 && horizontal[removeY * width + x]) count--
                val addY = y + radius + 1
                if (addY < height && horizontal[addY * width + x]) count++
            }
        }
        return result
    }

    /**
     * Computes a soft alpha mask in [0f, 1f] for blending an inpainted patch back onto
     * the original image without hard seams.
     */
    fun computeFeatherAlpha(
        dilatedMask: BooleanArray,
        width: Int,
        height: Int,
        featherRadius: Int = 6
    ): FloatArray {
        val alpha = FloatArray(dilatedMask.size) { if (dilatedMask[it]) 1f else 0f }
        if (featherRadius <= 0) return alpha

        val temp = FloatArray(dilatedMask.size)
        val kernelSize = featherRadius * 2 + 1

        // Horizontal box blur
        for (y in 0 until height) {
            val row = y * width
            var sum = 0f
            for (k in -featherRadius..featherRadius) {
                val sx = k.coerceIn(0, width - 1)
                sum += alpha[row + sx]
            }
            for (x in 0 until width) {
                temp[row + x] = sum / kernelSize
                val outX = (x - featherRadius).coerceIn(0, width - 1)
                val inX = (x + featherRadius + 1).coerceIn(0, width - 1)
                sum += alpha[row + inX] - alpha[row + outX]
            }
        }

        // Vertical box blur
        val out = FloatArray(dilatedMask.size)
        for (x in 0 until width) {
            var sum = 0f
            for (k in -featherRadius..featherRadius) {
                val sy = k.coerceIn(0, height - 1)
                sum += temp[sy * width + x]
            }
            for (y in 0 until height) {
                // Keep core mask at 1.0 and feather outward
                val blurred = (sum / kernelSize).coerceIn(0f, 1f)
                out[y * width + x] = if (dilatedMask[y * width + x]) max(0.85f, blurred) else blurred
                val outY = (y - featherRadius).coerceIn(0, height - 1)
                val inY = (y + featherRadius + 1).coerceIn(0, height - 1)
                sum += temp[inY * width + x] - temp[outY * width + x]
            }
        }
        return out
    }
}
