package com.ayan.objectremover.ui

import android.app.Application
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Path
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ayan.objectremover.inpaint.EngineType
import com.ayan.objectremover.inpaint.FastLocalInpaintingEngine
import com.ayan.objectremover.inpaint.ModelManager
import com.ayan.objectremover.inpaint.ModelStatus
import com.ayan.objectremover.inpaint.OnnxInpaintingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max

@Immutable
data class NormalizedPoint(val x: Float, val y: Float)

@Immutable
data class MaskStroke(
    val points: List<NormalizedPoint>,
    val brushRadiusRatio: Float
)

enum class EditorTool {
    BRUSH,
    PAN_ZOOM
}

data class ObjectRemoverUiState(
    val originalBitmap: Bitmap? = null,
    val currentBitmap: Bitmap? = null,
    val strokes: List<MaskStroke> = emptyList(),
    val activeStroke: MaskStroke? = null,
    val canUndoBitmap: Boolean = false,
    val brushSizeRatio: Float = 0.045f,
    val activeTool: EditorTool = EditorTool.BRUSH,
    val isComparingOriginal: Boolean = false,
    val isProcessing: Boolean = false,
    val processingProgress: Float = 0f,
    val engineType: EngineType = EngineType.FAST_LOCAL,
    val modelStatus: ModelStatus = ModelStatus(false, "No ONNX model loaded"),
    val isDownloadingModel: Boolean = false,
    val modelDownloadProgress: Float = 0f,
    val statusMessage: String? = null
)

class ObjectRemoverViewModel(application: Application) : AndroidViewModel(application) {

    private val modelManager = ModelManager(application.applicationContext)
    private val onnxEngine = OnnxInpaintingEngine(modelManager)
    private val fastLocalEngine = FastLocalInpaintingEngine()

    private val bitmapUndoStack = ArrayDeque<Bitmap>()

    private val _uiState = MutableStateFlow(ObjectRemoverUiState())
    val uiState: StateFlow<ObjectRemoverUiState> = _uiState.asStateFlow()

    init {
        refreshModelStatus()
    }

    fun refreshModelStatus() {
        val status = modelManager.getStatus()
        _uiState.update { state ->
            state.copy(
                modelStatus = status,
                engineType = if (status.isAvailable) EngineType.ONNX_AI else EngineType.FAST_LOCAL
            )
        }
    }

    fun loadImage(uri: Uri) {
        viewModelScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                decodeScaledBitmap(uri, maxDimension = 2560)
            }
            if (bitmap == null) {
                _uiState.update { it.copy(statusMessage = "Failed to load selected photo") }
                return@launch
            }
            bitmapUndoStack.clear()
            _uiState.update {
                it.copy(
                    originalBitmap = bitmap,
                    currentBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false),
                    strokes = emptyList(),
                    activeStroke = null,
                    canUndoBitmap = false,
                    activeTool = EditorTool.BRUSH,
                    statusMessage = null
                )
            }
        }
    }

    fun setBrushSizeRatio(ratio: Float) {
        _uiState.update { it.copy(brushSizeRatio = ratio.coerceIn(0.01f, 0.14f)) }
    }

    fun setActiveTool(tool: EditorTool) {
        _uiState.update { it.copy(activeTool = tool) }
    }

    fun setComparingOriginal(comparing: Boolean) {
        _uiState.update { it.copy(isComparingOriginal = comparing) }
    }

    fun setEngineType(type: EngineType) {
        if (type == EngineType.ONNX_AI && !_uiState.value.modelStatus.isAvailable) {
            _uiState.update { it.copy(statusMessage = "Load an ONNX model first to use AI mode") }
            return
        }
        _uiState.update { it.copy(engineType = type) }
    }

    fun startStroke(point: NormalizedPoint) {
        val ratio = _uiState.value.brushSizeRatio
        _uiState.update {
            it.copy(activeStroke = MaskStroke(listOf(point), ratio))
        }
    }

    fun appendStrokePoint(point: NormalizedPoint) {
        _uiState.update { state ->
            val current = state.activeStroke ?: return@update state
            state.copy(activeStroke = current.copy(points = current.points + point))
        }
    }

    fun finishStroke() {
        _uiState.update { state ->
            val finished = state.activeStroke ?: return@update state
            if (finished.points.isEmpty()) {
                state.copy(activeStroke = null)
            } else {
                state.copy(
                    strokes = state.strokes + finished,
                    activeStroke = null
                )
            }
        }
    }

    fun undo() {
        val state = _uiState.value
        if (state.strokes.isNotEmpty()) {
            _uiState.update { it.copy(strokes = it.strokes.dropLast(1)) }
        } else if (bitmapUndoStack.isNotEmpty()) {
            val previous = bitmapUndoStack.removeLast()
            _uiState.update {
                it.copy(
                    currentBitmap = previous,
                    canUndoBitmap = bitmapUndoStack.isNotEmpty()
                )
            }
        }
    }

    fun clearMask() {
        _uiState.update { it.copy(strokes = emptyList(), activeStroke = null) }
    }

    fun removeObject() {
        val state = _uiState.value
        val source = state.currentBitmap ?: return
        if (state.strokes.isEmpty() || state.isProcessing) return

        viewModelScope.launch {
            _uiState.update { it.copy(isProcessing = true, processingProgress = 0.05f) }

            val maskBitmap = withContext(Dispatchers.Default) {
                renderMaskBitmap(source.width, source.height, state.strokes)
            }

            val engine = if (state.engineType == EngineType.ONNX_AI && state.modelStatus.isAvailable) {
                onnxEngine
            } else {
                fastLocalEngine
            }

            val result = runCatching {
                engine.inpaint(source, maskBitmap) { progress ->
                    _uiState.update { it.copy(processingProgress = progress) }
                }
            }

            maskBitmap.recycle()

            result.onSuccess { outputBitmap ->
                bitmapUndoStack.addLast(source)
                if (bitmapUndoStack.size > 8) {
                    bitmapUndoStack.removeFirst()
                }
                _uiState.update {
                    it.copy(
                        currentBitmap = outputBitmap,
                        strokes = emptyList(),
                        activeStroke = null,
                        canUndoBitmap = bitmapUndoStack.isNotEmpty(),
                        isProcessing = false,
                        processingProgress = 0f,
                        statusMessage = "Removed using ${engine.displayName}"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isProcessing = false,
                        processingProgress = 0f,
                        statusMessage = "Inpainting failed: ${err.message ?: "Unknown error"}"
                    )
                }
            }
        }
    }

    fun importOnnxModel(uri: Uri) {
        viewModelScope.launch {
            val result = modelManager.importModelFromUri(uri)
            result.onSuccess { status ->
                _uiState.update {
                    it.copy(
                        modelStatus = status,
                        engineType = EngineType.ONNX_AI,
                        statusMessage = "ONNX model loaded (${"%.1f".format(status.sizeMb)} MB)"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(statusMessage = "Model import failed: ${err.message}")
                }
            }
        }
    }

    fun downloadOnnxModel(url: String) {
        if (url.isBlank()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isDownloadingModel = true, modelDownloadProgress = 0f) }
            val result = modelManager.downloadModelFromUrl(url) { p ->
                _uiState.update { it.copy(modelDownloadProgress = p) }
            }
            result.onSuccess { status ->
                _uiState.update {
                    it.copy(
                        isDownloadingModel = false,
                        modelDownloadProgress = 0f,
                        modelStatus = status,
                        engineType = EngineType.ONNX_AI,
                        statusMessage = "Model downloaded (${"%.1f".format(status.sizeMb)} MB)"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isDownloadingModel = false,
                        modelDownloadProgress = 0f,
                        statusMessage = "Download failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun deleteLocalModel() {
        onnxEngine.close()
        val status = modelManager.deleteLocalModel()
        _uiState.update {
            it.copy(
                modelStatus = status,
                engineType = if (status.isAvailable) EngineType.ONNX_AI else EngineType.FAST_LOCAL,
                statusMessage = "Local ONNX model removed"
            )
        }
    }

    fun saveToGallery() {
        val bitmap = _uiState.value.currentBitmap ?: return
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                writeBitmapToMediaStore(bitmap)
            }
            _uiState.update {
                it.copy(
                    statusMessage = if (saved) {
                        "Saved to Pictures/ObjectRemover"
                    } else {
                        "Failed to save image"
                    }
                )
            }
        }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    private fun renderMaskBitmap(width: Int, height: Int, strokes: List<MaskStroke>): Bitmap {
        val mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(mask)
        canvas.drawColor(Color.TRANSPARENT)

        val minDim = minOf(width, height).toFloat()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            val strokePx = (stroke.brushRadiusRatio * minDim) * 2f
            paint.strokeWidth = strokePx

            if (stroke.points.size == 1) {
                val pt = stroke.points[0]
                canvas.drawCircle(pt.x * width, pt.y * height, strokePx * 0.5f, dotPaint)
            } else {
                val path = Path()
                val first = stroke.points[0]
                path.moveTo(first.x * width, first.y * height)
                for (i in 1 until stroke.points.size) {
                    val p = stroke.points[i]
                    path.lineTo(p.x * width, p.y * height)
                }
                canvas.drawPath(path, paint)
            }
        }
        return mask
    }

    private fun decodeScaledBitmap(uri: Uri, maxDimension: Int): Bitmap? {
        val resolver = getApplication<Application>().contentResolver
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val source = ImageDecoder.createSource(resolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = true
                    val w = info.size.width
                    val h = info.size.height
                    val longest = max(w, h)
                    if (longest > maxDimension) {
                        val scale = maxDimension.toFloat() / longest
                        decoder.setTargetSize(
                            (w * scale).toInt().coerceAtLeast(1),
                            (h * scale).toInt().coerceAtLeast(1)
                        )
                    }
                }
            } else {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                var sampleSize = 1
                val longest = max(options.outWidth, options.outHeight)
                while (longest / sampleSize > maxDimension) {
                    sampleSize *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                resolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, decodeOpts)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun writeBitmapToMediaStore(bitmap: Bitmap): Boolean {
        val resolver = getApplication<Application>().contentResolver
        val filename = "ObjectRemover_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/ObjectRemover"
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false

        return try {
            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
            } ?: return false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            true
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }

    override fun onCleared() {
        super.onCleared()
        onnxEngine.close()
    }
}
