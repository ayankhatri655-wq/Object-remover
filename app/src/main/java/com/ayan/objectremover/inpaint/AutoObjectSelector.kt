package com.ayan.objectremover.inpaint

import android.graphics.Bitmap
import android.graphics.Color
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.Subject
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Tap-to-select object segmentation using Google ML Kit Subject Segmentation
 * with an edge-aware local region-growing fallback for background/small objects.
 */
class AutoObjectSelector {

    private val segmenter by lazy {
        val subjectOptions = SubjectSegmenterOptions.SubjectResultOptions.Builder()
            .enableConfidenceMask()
            .build()
        val options = SubjectSegmenterOptions.Builder()
            .enableMultipleSubjects(subjectOptions)
            .build()
        SubjectSegmentation.getClient(options)
    }

    private var cachedBitmapRef: Bitmap? = null
    private var cachedSubjects: List<Subject> = emptyList()

    suspend fun selectObjectAt(
        bitmap: Bitmap,
        normalizedX: Float,
        normalizedY: Float
    ): Bitmap? = withContext(Dispatchers.Default) {
        val tapX = (normalizedX * bitmap.width).roundToInt().coerceIn(0, bitmap.width - 1)
        val tapY = (normalizedY * bitmap.height).roundToInt().coerceIn(0, bitmap.height - 1)

        val subjects = getOrComputeSubjects(bitmap)
        val matched = findSubjectAt(subjects, tapX, tapY)
        if (matched != null) {
            subjectToMaskBitmap(matched, bitmap.width, bitmap.height)
        } else {
            regionGrowFallback(bitmap, tapX, tapY)
        }
    }

    private suspend fun getOrComputeSubjects(bitmap: Bitmap): List<Subject> {
        if (cachedBitmapRef === bitmap && cachedSubjects.isNotEmpty()) {
            return cachedSubjects
        }
        val result = runCatching {
            suspendCancellableCoroutine { cont ->
                val image = InputImage.fromBitmap(bitmap, 0)
                segmenter.process(image)
                    .addOnSuccessListener { segResult ->
                        if (cont.isActive) cont.resume(segResult.subjects)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(emptyList())
                    }
            }
        }.getOrDefault(emptyList())

        cachedBitmapRef = bitmap
        cachedSubjects = result
        return result
    }

    private fun findSubjectAt(subjects: List<Subject>, x: Int, y: Int): Subject? {
        for (subject in subjects) {
            val lx = x - subject.startX
            val ly = y - subject.startY
            if (lx < 0 || ly < 0 || lx >= subject.width || ly >= subject.height) continue
            val mask = subject.confidenceMask ?: continue
            val idx = ly * subject.width + lx
            if (idx in 0 until mask.limit() && mask.get(idx) >= 0.45f) {
                return subject
            }
        }
        return null
    }

    private fun subjectToMaskBitmap(subject: Subject, imageWidth: Int, imageHeight: Int): Bitmap? {
        val mask = subject.confidenceMask ?: return null
        val out = Bitmap.createBitmap(imageWidth, imageHeight, Bitmap.Config.ARGB_8888)
        val sw = subject.width
        val sh = subject.height
        val rowPixels = IntArray(sw)
        val startX = subject.startX.coerceIn(0, imageWidth - 1)
        val copyW = sw.coerceAtMost(imageWidth - startX)
        if (copyW <= 0) return null

        for (y in 0 until sh) {
            val dstY = subject.startY + y
            if (dstY !in 0 until imageHeight) continue
            for (x in 0 until copyW) {
                val conf = mask.get(y * sw + x)
                rowPixels[x] = if (conf >= 0.45f) Color.WHITE else Color.TRANSPARENT
            }
            out.setPixels(rowPixels, 0, sw, startX, dstY, copyW, 1)
        }
        return out
    }

    /**
     * Fast local color-similarity region growing when ML Kit doesn't detect a salient subject
     * at the tapped point (e.g. background poles, stains, shadows, small items).
     */
    private fun regionGrowFallback(bitmap: Bitmap, tapX: Int, tapY: Int): Bitmap? {
        val maxDim = 360
        val longest = max(bitmap.width, bitmap.height)
        val scale = if (longest > maxDim) maxDim.toFloat() / longest else 1f
        val sw = (bitmap.width * scale).roundToInt().coerceAtLeast(32)
        val sh = (bitmap.height * scale).roundToInt().coerceAtLeast(32)

        val small = Bitmap.createScaledBitmap(bitmap, sw, sh, true)
        val sx = (tapX * scale).roundToInt().coerceIn(0, sw - 1)
        val sy = (tapY * scale).roundToInt().coerceIn(0, sh - 1)

        val pixels = IntArray(sw * sh)
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        small.recycle()

        val seed = pixels[sy * sw + sx]
        val seedR = Color.red(seed)
        val seedG = Color.green(seed)
        val seedB = Color.blue(seed)

        val visited = BooleanArray(sw * sh)
        val maskPixels = IntArray(sw * sh)
        val queue = IntArray(sw * sh)
        var head = 0
        var tail = 0

        val maxRadius = (max(sw, sh) * 0.25f).toInt().coerceAtLeast(24)
        val maxPixels = (sw * sh * 0.15f).toInt()
        val threshold = 42

        val startIdx = sy * sw + sx
        visited[startIdx] = true
        queue[tail++] = startIdx

        var filled = 0
        while (head < tail && filled < maxPixels) {
            val idx = queue[head++]
            val cx = idx % sw
            val cy = idx / sw

            maskPixels[idx] = Color.WHITE
            filled++

            val neighbors = intArrayOf(
                if (cx > 0) idx - 1 else -1,
                if (cx < sw - 1) idx + 1 else -1,
                if (cy > 0) idx - sw else -1,
                if (cy < sh - 1) idx + sw else -1
            )

            for (nIdx in neighbors) {
                if (nIdx < 0 || visited[nIdx]) continue
                val nx = nIdx % sw
                val ny = nIdx / sw
                if (abs(nx - sx) > maxRadius || abs(ny - sy) > maxRadius) continue

                val c = pixels[nIdx]
                val diff = max(
                    abs(Color.red(c) - seedR),
                    max(abs(Color.green(c) - seedG), abs(Color.blue(c) - seedB))
                )
                if (diff <= threshold) {
                    visited[nIdx] = true
                    queue[tail++] = nIdx
                }
            }
        }

        if (filled < 4) return null
        val smallMask = Bitmap.createBitmap(maskPixels, sw, sh, Bitmap.Config.ARGB_8888)
        val fullMask = Bitmap.createScaledBitmap(smallMask, bitmap.width, bitmap.height, false)
        smallMask.recycle()
        return fullMask
    }

    fun clearCache() {
        cachedBitmapRef = null
        cachedSubjects = emptyList()
    }

    fun close() {
        clearCache()
        segmenter.close()
    }
}
