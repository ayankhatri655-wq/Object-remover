package com.ayan.objectremover.inpaint

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * On-device AI inpainting engine powered by ONNX Runtime Mobile.
 * Supports:
 * 1. MI-GAN Pipeline v2 (uint8 `image` [1,3,H,W] + uint8 `mask` [1,1,H,W], 255=keep, 0=erase)
 * 2. MI-GAN Raw 4-channel float32 ([1,4,H,W], ch0=mask-0.5, ch1..3=RGB*mask)
 * 3. LaMa dual-input float32 (`image` [1,3,H,W] in [0,1] + `mask` [1,1,H,W] in {0,1})
 */
class OnnxInpaintingEngine(
    private val modelManager: ModelManager
) : InpaintingEngine {

    override val engineType: EngineType = EngineType.ONNX_AI
    override val displayName: String = "ONNX AI (MI-GAN / LaMa)"

    private val ortEnv: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    private var cachedSession: OrtSession? = null
    private var cachedModelPath: String? = null

    private fun getOrCreateSession(): OrtSession {
        val status = modelManager.getStatus()
        require(status.isAvailable) { "No ONNX model loaded" }

        if (cachedSession != null && cachedModelPath == status.modelPath) {
            return cachedSession!!
        }

        cachedSession?.close()

        val options = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(4)
            try {
                addNnapi()
            } catch (_: Throwable) {
                // NNAPI may be unavailable for some dynamic ops; CPU/XNNPACK still runs.
            }
        }

        val session = if (modelManager.hasBundledAsset()) {
            val file = modelManager.getOrExtractBundledAssetFile()
            ortEnv.createSession(file.absolutePath, options)
        } else {
            val file = modelManager.getModelFileOrNull()
                ?: error("ONNX model file not found")
            ortEnv.createSession(file.absolutePath, options)
        }

        cachedSession = session
        cachedModelPath = status.modelPath
        return session
    }

    override suspend fun inpaint(
        source: Bitmap,
        mask: Bitmap,
        onProgress: (Float) -> Unit
    ): Bitmap = withContext(Dispatchers.Default) {
        val session = getOrCreateSession()

        if (isUint8PipelineModel(session)) {
            runUint8PipelineWithCrop(session, source, mask, onProgress)
        } else {
            val inputSize = inferInputSize(session)
            CropAndBlendHelper.processCropAndBlend(
                source = source,
                maskBitmap = mask,
                modelInputSize = inputSize,
                dilationRadius = 8,
                featherRadius = 10,
                onProgress = onProgress
            ) { cropSource, dilatedMask ->
                runFloatModelOnPatch(session, cropSource, dilatedMask, inputSize)
            }
        }
    }

    private fun isUint8PipelineModel(session: OrtSession): Boolean {
        val firstInfo = session.inputInfo.values.firstOrNull()?.info as? TensorInfo
        return firstInfo?.type == OnnxJavaType.UINT8
    }

    /**
     * Runs `migan_pipeline_v2.onnx` (uint8 image + uint8 mask) on a context-padded crop
     * capped to 1024px so memory stays bounded while preserving full resolution outside the mask.
     */
    private fun runUint8PipelineWithCrop(
        session: OrtSession,
        source: Bitmap,
        maskBitmap: Bitmap,
        onProgress: (Float) -> Unit
    ): Bitmap {
        val w = source.width
        val h = source.height
        val rawMask = CropAndBlendHelper.extractMaskBoolean(maskBitmap)
        val bounds = MaskGeometry.computeCropBounds(
            mask = rawMask,
            imageWidth = w,
            imageHeight = h,
            minCropSize = 768,
            paddingRatio = 0.55f
        ) ?: return source.copy(Bitmap.Config.ARGB_8888, true)

        onProgress(0.15f)

        val cropSource = Bitmap.createBitmap(source, bounds.left, bounds.top, bounds.width, bounds.height)
        val maxCropDim = maxOf(bounds.width, bounds.height)
        val scale = if (maxCropDim > 1024) 1024f / maxCropDim else 1f
        val inferW = (bounds.width * scale).roundToInt().coerceAtLeast(64)
        val inferH = (bounds.height * scale).roundToInt().coerceAtLeast(64)

        val inferBitmap = if (inferW != bounds.width || inferH != bounds.height) {
            Bitmap.createScaledBitmap(cropSource, inferW, inferH, true)
        } else {
            cropSource
        }

        // Build dilated mask at inference resolution (255 = keep, 0 = erase)
        val scaledMask = BooleanArray(inferW * inferH)
        for (y in 0 until inferH) {
            val sy = bounds.top + (y.toFloat() / inferH * bounds.height).toInt().coerceIn(0, bounds.height - 1)
            val rowOffset = sy * w
            for (x in 0 until inferW) {
                val sx = bounds.left + (x.toFloat() / inferW * bounds.width).toInt().coerceIn(0, bounds.width - 1)
                scaledMask[y * inferW + x] = rawMask[rowOffset + sx]
            }
        }
        val dilatedMask = MaskGeometry.dilateMask(scaledMask, inferW, inferH, radius = 5)

        val planeSize = inferW * inferH
        val pixels = IntArray(planeSize)
        inferBitmap.getPixels(pixels, 0, inferW, 0, 0, inferW, inferH)

        val imgBytes = ByteArray(3 * planeSize)
        val maskBytes = ByteArray(planeSize)
        for (i in 0 until planeSize) {
            val p = pixels[i]
            imgBytes[i] = Color.red(p).toByte()
            imgBytes[planeSize + i] = Color.green(p).toByte()
            imgBytes[2 * planeSize + i] = Color.blue(p).toByte()
            maskBytes[i] = if (dilatedMask[i]) 0.toByte() else 255.toByte()
        }

        onProgress(0.35f)

        val inputNames = session.inputNames.toList()
        val imageName = inputNames.firstOrNull { it.contains("image", ignoreCase = true) } ?: inputNames[0]
        val maskName = inputNames.firstOrNull { it.contains("mask", ignoreCase = true) } ?: inputNames[1]

        val imgTensor = OnnxTensor.createTensor(
            ortEnv,
            ByteBuffer.wrap(imgBytes),
            longArrayOf(1, 3, inferH.toLong(), inferW.toLong()),
            OnnxJavaType.UINT8
        )
        val maskTensor = OnnxTensor.createTensor(
            ortEnv,
            ByteBuffer.wrap(maskBytes),
            longArrayOf(1, 1, inferH.toLong(), inferW.toLong()),
            OnnxJavaType.UINT8
        )

        val inpaintedInferBitmap = try {
            session.run(mapOf(imageName to imgTensor, maskName to maskTensor)).use { result ->
                decodeUint8Output(result.get(0).value, inferW, inferH)
            }
        } finally {
            imgTensor.close()
            maskTensor.close()
        }

        onProgress(0.85f)

        val restoredCrop = if (inferW != bounds.width || inferH != bounds.height) {
            Bitmap.createScaledBitmap(inpaintedInferBitmap, bounds.width, bounds.height, true)
        } else {
            inpaintedInferBitmap
        }

        val cropMask = BooleanArray(bounds.width * bounds.height)
        for (cy in 0 until bounds.height) {
            val srcRow = (bounds.top + cy) * w
            val dstRow = cy * bounds.width
            for (cx in 0 until bounds.width) {
                cropMask[dstRow + cx] = rawMask[srcRow + bounds.left + cx]
            }
        }
        val dilatedCropMask = MaskGeometry.dilateMask(cropMask, bounds.width, bounds.height, radius = 6)
        val featherAlpha = MaskGeometry.computeFeatherAlpha(dilatedCropMask, bounds.width, bounds.height, featherRadius = 8)

        val resultBitmap = source.copy(Bitmap.Config.ARGB_8888, true)
        val origCropPixels = IntArray(bounds.width * bounds.height)
        val newCropPixels = IntArray(bounds.width * bounds.height)
        resultBitmap.getPixels(origCropPixels, 0, bounds.width, bounds.left, bounds.top, bounds.width, bounds.height)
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
        resultBitmap.setPixels(origCropPixels, 0, bounds.width, bounds.left, bounds.top, bounds.width, bounds.height)

        if (inferBitmap !== cropSource) inferBitmap.recycle()
        cropSource.recycle()
        if (restoredCrop !== inpaintedInferBitmap) restoredCrop.recycle()
        inpaintedInferBitmap.recycle()

        onProgress(1f)
        return resultBitmap
    }

    @Suppress("UNCHECKED_CAST")
    private fun decodeUint8Output(outputValue: Any?, width: Int, height: Int): Bitmap {
        val outPixels = IntArray(width * height)
        val array4d = outputValue as? Array<Array<Array<ByteArray>>>
            ?: error("Unexpected UINT8 ONNX output type: ${outputValue?.javaClass?.name}")
        val batch = array4d[0] // [3, H, W]
        val rPlane = batch[0]
        val gPlane = batch[1]
        val bPlane = batch[2]
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val r = rPlane[y][x].toInt() and 0xFF
                val g = gPlane[y][x].toInt() and 0xFF
                val b = bPlane[y][x].toInt() and 0xFF
                outPixels[row + x] = Color.rgb(r, g, b)
            }
        }
        return Bitmap.createBitmap(outPixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun inferInputSize(session: OrtSession): Int {
        val firstInfo = session.inputInfo.values.firstOrNull()?.info as? TensorInfo
        val shape = firstInfo?.shape
        if (shape != null && shape.size == 4) {
            val h = shape[2].toInt()
            if (h in 128..1024) return h
        }
        return DEFAULT_INPUT_SIZE
    }

    private fun runFloatModelOnPatch(
        session: OrtSession,
        cropSource: Bitmap,
        dilatedMask: BooleanArray,
        size: Int
    ): Bitmap {
        val pixels = IntArray(size * size)
        cropSource.getPixels(pixels, 0, size, 0, 0, size, size)

        val inputNames = session.inputNames.toList()
        val tensorsToClose = mutableListOf<OnnxTensor>()

        try {
            val inputs = mutableMapOf<String, OnnxTensor>()

            if (inputNames.size == 1) {
                // MI-GAN raw 4-channel NCHW: ch0 = mask - 0.5, ch1..3 = RGB * mask
                val name = inputNames[0]
                val planeSize = size * size
                val data = FloatArray(4 * planeSize)
                for (i in 0 until planeSize) {
                    val p = pixels[i]
                    val keepMask = if (dilatedMask[i]) 0f else 1f
                    val r = (Color.red(p) / 127.5f) - 1f
                    val g = (Color.green(p) / 127.5f) - 1f
                    val b = (Color.blue(p) / 127.5f) - 1f
                    data[i] = keepMask - 0.5f
                    data[planeSize + i] = r * keepMask
                    data[2 * planeSize + i] = g * keepMask
                    data[3 * planeSize + i] = b * keepMask
                }
                val tensor = OnnxTensor.createTensor(
                    ortEnv,
                    FloatBuffer.wrap(data),
                    longArrayOf(1, 4, size.toLong(), size.toLong())
                )
                tensorsToClose += tensor
                inputs[name] = tensor
            } else {
                // Dual-input (LaMa style): image [1, 3, H, W] in [0, 1] + mask [1, 1, H, W] in {0, 1}
                val imageName = inputNames.firstOrNull { it.contains("image", ignoreCase = true) }
                    ?: inputNames[0]
                val maskName = inputNames.firstOrNull { it.contains("mask", ignoreCase = true) }
                    ?: inputNames[1]

                val planeSize = size * size
                val imgData = FloatArray(3 * planeSize)
                val maskData = FloatArray(planeSize)

                for (i in 0 until planeSize) {
                    val p = pixels[i]
                    imgData[i] = Color.red(p) / 255f
                    imgData[planeSize + i] = Color.green(p) / 255f
                    imgData[2 * planeSize + i] = Color.blue(p) / 255f
                    maskData[i] = if (dilatedMask[i]) 1f else 0f
                }

                val imgTensor = OnnxTensor.createTensor(
                    ortEnv,
                    FloatBuffer.wrap(imgData),
                    longArrayOf(1, 3, size.toLong(), size.toLong())
                )
                val maskTensor = OnnxTensor.createTensor(
                    ortEnv,
                    FloatBuffer.wrap(maskData),
                    longArrayOf(1, 1, size.toLong(), size.toLong())
                )
                tensorsToClose += imgTensor
                tensorsToClose += maskTensor
                inputs[imageName] = imgTensor
                inputs[maskName] = maskTensor
            }

            session.run(inputs).use { result ->
                return decodeFloatOutput(result.get(0).value, size)
            }
        } finally {
            tensorsToClose.forEach { it.close() }
        }
    }

    private enum class OutputScale {
        NEG_ONE_TO_ONE,
        ZERO_TO_ONE,
        ZERO_TO_255
    }

    @Suppress("UNCHECKED_CAST")
    private fun decodeFloatOutput(outputValue: Any?, size: Int): Bitmap {
        val outPixels = IntArray(size * size)
        val array4d = outputValue as? Array<Array<Array<FloatArray>>>
            ?: error("Unexpected float ONNX output tensor type: ${outputValue?.javaClass?.name}")

        val batch = array4d[0]
        val isNchw = batch.size == 3 || batch.size == 4

        if (isNchw) {
            val rPlane = batch[0]
            val gPlane = batch[1]
            val bPlane = batch[2]
            val scale = detectScaleNchw(rPlane)
            for (y in 0 until size) {
                val row = y * size
                for (x in 0 until size) {
                    val r = denormalize(rPlane[y][x], scale)
                    val g = denormalize(gPlane[y][x], scale)
                    val b = denormalize(bPlane[y][x], scale)
                    outPixels[row + x] = Color.rgb(r, g, b)
                }
            }
        } else {
            val scale = detectScaleNhwc(batch)
            for (y in 0 until size) {
                val row = y * size
                for (x in 0 until size) {
                    val px = batch[y][x]
                    val r = denormalize(px[0], scale)
                    val g = denormalize(px[1], scale)
                    val b = denormalize(px[2], scale)
                    outPixels[row + x] = Color.rgb(r, g, b)
                }
            }
        }

        return Bitmap.createBitmap(outPixels, size, size, Bitmap.Config.ARGB_8888)
    }

    private fun detectScaleNchw(plane: Array<FloatArray>): OutputScale {
        var minVal = Float.MAX_VALUE
        var maxVal = -Float.MAX_VALUE
        for (y in plane.indices step 8) {
            for (x in plane[y].indices step 8) {
                val v = plane[y][x]
                if (v < minVal) minVal = v
                if (v > maxVal) maxVal = v
            }
        }
        return when {
            maxVal > 2.0f -> OutputScale.ZERO_TO_255
            minVal < -0.05f -> OutputScale.NEG_ONE_TO_ONE
            else -> OutputScale.ZERO_TO_ONE
        }
    }

    private fun detectScaleNhwc(batch: Array<Array<FloatArray>>): OutputScale {
        var minVal = Float.MAX_VALUE
        var maxVal = -Float.MAX_VALUE
        for (y in batch.indices step 8) {
            for (x in batch[y].indices step 8) {
                val v = batch[y][x][0]
                if (v < minVal) minVal = v
                if (v > maxVal) maxVal = v
            }
        }
        return when {
            maxVal > 2.0f -> OutputScale.ZERO_TO_255
            minVal < -0.05f -> OutputScale.NEG_ONE_TO_ONE
            else -> OutputScale.ZERO_TO_ONE
        }
    }

    private fun denormalize(value: Float, scale: OutputScale): Int {
        val scaled = when (scale) {
            OutputScale.NEG_ONE_TO_ONE -> (value + 1f) * 127.5f
            OutputScale.ZERO_TO_ONE -> value * 255f
            OutputScale.ZERO_TO_255 -> value
        }
        return scaled.roundToInt().coerceIn(0, 255)
    }

    fun close() {
        cachedSession?.close()
        cachedSession = null
    }

    companion object {
        const val DEFAULT_INPUT_SIZE = 512
    }
}
