package com.ayan.objectremover.inpaint

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.roundToInt

/**
 * Crops the region around the user's mask, runs a fixed-size patch processor (e.g. 512x512),
 * and feather-blends the result back into the full-resolution source bitmap.
 */
object CropAndBlendHelper {

    fun extractMaskBoolean(maskBitmap: Bitmap): BooleanArray {
        val w = maskBitmap.width
        val h = maskBitmap.height
        val pixels = IntArray(w * h)
        maskBitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return BooleanArray(w * h) { i ->
            Color.alpha(pixels[i]) > 20 || Color.red(pixels[i]) > 20
        }
    }

    inline fun processCropAndBlend(
        source: Bitmap,
        maskBitmap: Bitmap,
        modelInputSize: Int = 512,
        dilationRadius: Int = 6,
        featherRadius: Int = 8,
        onProgress: (Float) -> Unit = {},
        patchProcessor: (cropSource: Bitmap, cropMask: BooleanArray) -> Bitmap
    ): Bitmap {
        val w = source.width
        val h = source.height
        val rawMask = extractMaskBoolean(maskBitmap)
        val bounds = MaskGeometry.computeCropBounds(
            mask = rawMask,
            imageWidth = w,
            imageHeight = h,
            minCropSize = modelInputSize
        ) ?: return source.copy(Bitmap.Config.ARGB_8888, true)

        onProgress(0.1f)

        val cropSource = Bitmap.createBitmap(source, bounds.left, bounds.top, bounds.width, bounds.height)
        val scaledSource = if (bounds.width != modelInputSize || bounds.height != modelInputSize) {
            Bitmap.createScaledBitmap(cropSource, modelInputSize, modelInputSize, true)
        } else {
            cropSource
        }

        // Extract and scale mask to modelInputSize x modelInputSize
        val scaledMask = BooleanArray(modelInputSize * modelInputSize)
        for (my in 0 until modelInputSize) {
            val sy = bounds.top + (my.toFloat() / modelInputSize * bounds.height).toInt()
                .coerceIn(0, bounds.height - 1)
            val rowOffset = sy * w
            for (mx in 0 until modelInputSize) {
                val sx = bounds.left + (mx.toFloat() / modelInputSize * bounds.width).toInt()
                    .coerceIn(0, bounds.width - 1)
                scaledMask[my * modelInputSize + mx] = rawMask[rowOffset + sx]
            }
        }

        val dilatedScaledMask = MaskGeometry.dilateMask(
            mask = scaledMask,
            width = modelInputSize,
            height = modelInputSize,
            radius = dilationRadius
        )

        onProgress(0.25f)
        val inpaintedPatch = patchProcessor(scaledSource, dilatedScaledMask)
        onProgress(0.85f)

        val restoredCrop = if (bounds.width != modelInputSize || bounds.height != modelInputSize) {
            Bitmap.createScaledBitmap(inpaintedPatch, bounds.width, bounds.height, true)
        } else {
            inpaintedPatch
        }

        // Build full-crop mask and feather alpha for seamless blending
        val cropMask = BooleanArray(bounds.width * bounds.height)
        for (cy in 0 until bounds.height) {
            val srcRow = (bounds.top + cy) * w
            val dstRow = cy * bounds.width
            for (cx in 0 until bounds.width) {
                cropMask[dstRow + cx] = rawMask[srcRow + bounds.left + cx]
            }
        }
        val dilatedCropMask = MaskGeometry.dilateMask(
            mask = cropMask,
            width = bounds.width,
            height = bounds.height,
            radius = dilationRadius
        )
        val featherAlpha = MaskGeometry.computeFeatherAlpha(
            dilatedMask = dilatedCropMask,
            width = bounds.width,
            height = bounds.height,
            featherRadius = featherRadius
        )

        val result = source.copy(Bitmap.Config.ARGB_8888, true)
        val origCropPixels = IntArray(bounds.width * bounds.height)
        val newCropPixels = IntArray(bounds.width * bounds.height)
        result.getPixels(origCropPixels, 0, bounds.width, bounds.left, bounds.top, bounds.width, bounds.height)
        restoredCrop.getPixels(newCropPixels, 0, bounds.width, 0, 0, bounds.width, bounds.height)

        for (i in origCropPixels.indices) {
            val a = featherAlpha[i]
            if (a <= 0.001f) continue
            val orig = origCropPixels[i]
            val rep = newCropPixels[i]
            val r = (Color.red(orig) * (1f - a) + Color.red(rep) * a).roundToInt().coerceIn(0, 255)
            val g = (Color.green(orig) * (1f - a) + Color.green(rep) * a).roundToInt().coerceIn(0, 255)
            val b = (Color.blue(orig) * (1f - a) + Color.blue(rep) * a).roundToInt().coerceIn(0, 255)
            origCropPixels[i] = Color.rgb(r, g, b)
        }

        result.setPixels(origCropPixels, 0, bounds.width, bounds.left, bounds.top, bounds.width, bounds.height)

        if (scaledSource !== cropSource) scaledSource.recycle()
        cropSource.recycle()
        if (restoredCrop !== inpaintedPatch) restoredCrop.recycle()
        inpaintedPatch.recycle()

        onProgress(1f)
        return result
    }
}
