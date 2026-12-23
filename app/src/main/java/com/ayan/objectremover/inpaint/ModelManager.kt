package com.ayan.objectremover.inpaint

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class ModelStatus(
    val isAvailable: Boolean,
    val sourceLabel: String,
    val sizeMb: Float = 0f,
    val modelPath: String? = null
)

/**
 * Manages on-device ONNX inpainting model files (MI-GAN / LaMa .onnx).
 * Checks bundled assets first, then user-imported/downloaded models in app internal storage.
 */
class ModelManager(private val context: Context) {

    private val modelsDir: File
        get() = File(context.filesDir, "models").apply { mkdirs() }

    private val localModelFile: File
        get() = File(modelsDir, MODEL_FILENAME)

    fun getStatus(): ModelStatus {
        val assetExists = try {
            context.assets.list("")?.contains(MODEL_FILENAME) == true
        } catch (_: Exception) {
            false
        }

        if (assetExists) {
            return ModelStatus(
                isAvailable = true,
                sourceLabel = "Bundled ONNX Model",
                sizeMb = 0f,
                modelPath = "asset://$MODEL_FILENAME"
            )
        }

        val file = localModelFile
        if (file.exists() && file.length() > 1024L) {
            return ModelStatus(
                isAvailable = true,
                sourceLabel = "On-Device ONNX (${file.name})",
                sizeMb = file.length() / (1024f * 1024f),
                modelPath = file.absolutePath
            )
        }

        return ModelStatus(
            isAvailable = false,
            sourceLabel = "No ONNX model loaded (using Fast Local)"
        )
    }

    fun getModelFileOrNull(): File? {
        val file = localModelFile
        return if (file.exists() && file.length() > 1024L) file else null
    }

    fun hasBundledAsset(): Boolean {
        return try {
            context.assets.list("")?.contains(MODEL_FILENAME) == true
        } catch (_: Exception) {
            false
        }
    }

    fun readBundledAssetBytes(): ByteArray {
        return context.assets.open(MODEL_FILENAME).use { it.readBytes() }
    }

    suspend fun importModelFromUri(uri: Uri): Result<ModelStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val tempFile = File(modelsDir, "$MODEL_FILENAME.tmp")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            } ?: error("Unable to open selected file")

            if (tempFile.length() < 1024L) {
                tempFile.delete()
                error("Selected file is too small to be a valid ONNX model")
            }

            if (localModelFile.exists()) localModelFile.delete()
            if (!tempFile.renameTo(localModelFile)) {
                tempFile.copyTo(localModelFile, overwrite = true)
                tempFile.delete()
            }
            getStatus()
        }
    }

    suspend fun downloadModelFromUrl(
        urlString: String,
        onProgress: (Float) -> Unit
    ): Result<ModelStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val url = URL(urlString.trim())
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }
            conn.connect()
            if (conn.responseCode !in 200..299) {
                error("HTTP ${conn.responseCode}: ${conn.responseMessage}")
            }

            val totalBytes = conn.contentLengthLong
            val tempFile = File(modelsDir, "$MODEL_FILENAME.tmp")
            conn.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var downloaded = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            onProgress((downloaded.toFloat() / totalBytes).coerceIn(0f, 1f))
                        }
                    }
                }
            }

            if (localModelFile.exists()) localModelFile.delete()
            if (!tempFile.renameTo(localModelFile)) {
                tempFile.copyTo(localModelFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(1f)
            getStatus()
        }
    }

    fun deleteLocalModel(): ModelStatus {
        if (localModelFile.exists()) {
            localModelFile.delete()
        }
        return getStatus()
    }

    companion object {
        const val MODEL_FILENAME = "inpaint.onnx"
        const val RECOMMENDED_MIGAN_URL =
            "https://huggingface.co/andraniksargsyan/migan/resolve/main/migan_pipeline_v2.onnx"
    }
}
