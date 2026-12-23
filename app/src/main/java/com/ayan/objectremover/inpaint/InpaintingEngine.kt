package com.ayan.objectremover.inpaint

import android.graphics.Bitmap

enum class EngineType {
    ONNX_AI,
    FAST_LOCAL
}

/**
 * Common interface for on-device image inpainting engines.
 */
interface InpaintingEngine {
    val engineType: EngineType
    val displayName: String

    /**
     * Removes the masked region from [source].
     *
     * @param source Full-resolution ARGB_8888 source bitmap.
     * @param mask Same-dimension bitmap where non-transparent / non-black pixels mark the object to remove.
     * @param onProgress Progress callback in [0f, 1f].
     */
    suspend fun inpaint(
        source: Bitmap,
        mask: Bitmap,
        onProgress: (Float) -> Unit = {}
    ): Bitmap
}
