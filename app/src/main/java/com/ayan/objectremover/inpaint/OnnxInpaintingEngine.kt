package com.ayan.objectremover.inpaint

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * On-device AI inpainting engine powered by ONNX Runtime Mobile.
 * Supports both single-tensor 4-channel models (MI-GAN style: RGB + mask)
 * and dual-tensor models (LaMa style: image [1,3,H,W] + mask [1,1,H,W]).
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
                // NNAPI may be unavailable on some emulators/devices; CPU/XNNPACK still runs.
            }
        }

        val session = if (modelManager.hasBundledAsset()) {
            val bytes = modelManager.readBundledAssetBytes()
            ortEnv.createSession(bytes, options)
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
        val inputSize = inferInputSize(session)

        CropAndBlendHelper.processCropAndBlend(
            source = source,
            maskBitmap = mask,
            modelInputSize = inputSize,
            dilationRadius = 6,
            featherRadius = 8,
            onProgress = onProgress
        ) { cropSource, dilatedMask ->
            runModelOnPatch(session, cropSource, dilatedMask, inputSize)
        }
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

    private fun runModelOnPatch(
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
                // MI-GAN 4-channel NCHW: [1, 4, H, W], RGB in [-1, 1], channel 3 = 0.5 - mask
                val name = inputNames[0]
                val planeSize = size * size
                val data = FloatArray(4 * planeSize)
                for (i in 0 until planeSize) {
                    val p = pixels[i]
                    val masked = dilatedMask[i]
                    val r = (Color.red(p) / 127.5f) - 1f
                    val g = (Color.green(p) / 127.5f) - 1f
                    val b = (Color.blue(p) / 127.5f) - 1f
                    data[i] = if (masked) 0f else r
                    data[planeSize + i] = if (masked) 0f else g
                    data[2 * planeSize + i] = if (masked) 0f else b
                    data[3 * planeSize + i] = if (masked) -0.5f else 0.5f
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
                val outputValue = result.get(0).value
                return decodeOutputTensorToBitmap(outputValue, size)
            }
        } finally {
            tensorsToClose.forEach { it.close() }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun decodeOutputTensorToBitmap(outputValue: Any?, size: Int): Bitmap {
        val outPixels = IntArray(size * size)
        val array4d = outputValue as? Array<Array<Array<FloatArray>>>
            ?: error("Unexpected ONNX output tensor type: ${outputValue?.javaClass?.name}")

        val batch = array4d[0]
        val isNchw = batch.size == 3 || batch.size == 4

        if (isNchw) {
            val rPlane = batch[0]
            val gPlane = batch[1]
            val bPlane = batch[2]
            val usesNegOneToOne = detectNegOneToOne(rPlane)
            for (y in 0 until size) {
                val row = y * size
                for (x in 0 until size) {
                    val r = denormalize(rPlane[y][x], usesNegOneToOne)
                    val g = denormalize(gPlane[y][x], usesNegOneToOne)
                    val b = denormalize(bPlane[y][x], usesNegOneToOne)
                    outPixels[row + x] = Color.rgb(r, g, b)
                }
            }
        } else {
            // NHWC [1, H, W, 3]
            val usesNegOneToOne = batch[0][0][0] < -0.05f
            for (y in 0 until size) {
                val row = y * size
                for (x in 0 until size) {
                    val px = batch[y][x]
                    val r = denormalize(px[0], usesNegOneToOne)
                    val g = denormalize(px[1], usesNegOneToOne)
                    val b = denormalize(px[2], usesNegOneToOne)
                    outPixels[row + x] = Color.rgb(r, g, b)
                }
            }
        }

        return Bitmap.createBitmap(outPixels, size, size, Bitmap.Config.ARGB_8888)
    }

    private fun detectNegOneToOne(plane: Array<FloatArray>): Boolean {
        for (y in plane.indices step 16) {
            for (x in plane[y].indices step 16) {
                if (plane[y][x] < -0.05f) return true
            }
        }
        return false
    }

    private fun denormalize(value: Float, negOneToOne: Boolean): Int {
        val scaled = if (negOneToOne) {
            ((value + 1f) * 127.5f)
        } else if (value <= 1.5f && value >= -0.2f) {
            value * 255f
        } else {
            value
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
