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
import com.ayan.objectremover.inpaint.AutoObjectSelector
import com.ayan.objectremover.inpaint.EngineType
import com.ayan.objectremover.inpaint.FastLocalInpaintingEngine
import com.ayan.objectremover.inpaint.ModelManager
import com.ayan.objectremover.inpaint.ModelStatus
import com.ayan.objectremover.inpaint.OnnxInpaintingEngine
import com.ayan.objectremover.inpaint.VideoInfo
import com.ayan.objectremover.inpaint.VideoObjectRemover
import java.io.File
import java.io.FileInputStream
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

sealed interface MaskAction {
    data class BrushStroke(
        val points: List<NormalizedPoint>,
        val brushRadiusRatio: Float
    ) : MaskAction

    data class FilledLoop(
        val points: List<NormalizedPoint>
    ) : MaskAction

    data class AutoMask(
        val maskBitmap: Bitmap
    ) : MaskAction
}

enum class EditorTool {
    BRUSH,
    CIRCLE_FILL,
    AUTO_SELECT
}

data class ObjectRemoverUiState(
    val originalBitmap: Bitmap? = null,
    val currentBitmap: Bitmap? = null,
    val maskActions: List<MaskAction> = emptyList(),
    val activeStrokePoints: List<NormalizedPoint> = emptyList(),
    val canUndoBitmap: Boolean = false,
    val brushSizeRatio: Float = 0.045f,
    val isAdjustingBrushSize: Boolean = false,
    val activeTool: EditorTool = EditorTool.BRUSH,
    val isComparingOriginal: Boolean = false,
    val isSelectingObject: Boolean = false,
    val isProcessing: Boolean = false,
    val processingProgress: Float = 0f,
    val processingDetail: String? = null,
    val videoInfo: VideoInfo? = null,
    val videoScrubMs: Long = 0L,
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
    private val autoSelector = AutoObjectSelector()
    private val videoRemover = VideoObjectRemover(application.applicationContext)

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
            autoSelector.clearCache()
            bitmapUndoStack.clear()
            _uiState.update {
                it.copy(
                    originalBitmap = bitmap,
                    currentBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false),
                    videoInfo = null,
                    videoScrubMs = 0L,
                    maskActions = emptyList(),
                    activeStrokePoints = emptyList(),
                    canUndoBitmap = false,
                    activeTool = EditorTool.BRUSH,
                    statusMessage = null
                )
            }
        }
    }

    fun loadVideo(uri: Uri) {
        viewModelScope.launch {
            val info = videoRemover.inspectVideo(uri)
            if (info == null) {
                _uiState.update { it.copy(statusMessage = "Failed to load selected video") }
                return@launch
            }
            val frame = videoRemover.extractPreviewFrame(uri, 0L)
            if (frame == null) {
                _uiState.update { it.copy(statusMessage = "Unable to decode video preview frame") }
                return@launch
            }
            autoSelector.clearCache()
            bitmapUndoStack.clear()
            _uiState.update {
                it.copy(
                    originalBitmap = frame,
                    currentBitmap = frame.copy(Bitmap.Config.ARGB_8888, false),
                    videoInfo = info,
                    videoScrubMs = 0L,
                    maskActions = emptyList(),
                    activeStrokePoints = emptyList(),
                    canUndoBitmap = false,
                    activeTool = EditorTool.BRUSH,
                    statusMessage = "Video loaded (${"%.1f".format(info.durationMs / 1000f)}s • ${info.totalFrames} frames)"
                )
            }
        }
    }

    fun scrubVideo(timeMs: Long) {
        val info = _uiState.value.videoInfo ?: return
        val clamped = timeMs.coerceIn(0L, info.durationMs)
        _uiState.update { it.copy(videoScrubMs = clamped) }
        viewModelScope.launch {
            val frame = videoRemover.extractPreviewFrame(info.uri, clamped) ?: return@launch
            autoSelector.clearCache()
            _uiState.update {
                it.copy(
                    originalBitmap = frame,
                    currentBitmap = frame.copy(Bitmap.Config.ARGB_8888, false)
                )
            }
        }
    }

    fun setBrushSizeRatio(ratio: Float) {
        _uiState.update {
            it.copy(
                brushSizeRatio = ratio.coerceIn(0.01f, 0.14f),
                isAdjustingBrushSize = true
            )
        }
    }

    fun finishAdjustingBrushSize() {
        _uiState.update { it.copy(isAdjustingBrushSize = false) }
    }

    fun setActiveTool(tool: EditorTool) {
        _uiState.update { it.copy(activeTool = tool, activeStrokePoints = emptyList()) }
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
        _uiState.update { it.copy(activeStrokePoints = listOf(point)) }
    }

    fun appendStrokePoint(point: NormalizedPoint) {
        _uiState.update { state ->
            if (state.activeStrokePoints.isEmpty()) return@update state
            state.copy(activeStrokePoints = state.activeStrokePoints + point)
        }
    }

    fun cancelActiveStroke() {
        _uiState.update { it.copy(activeStrokePoints = emptyList()) }
    }

    fun finishStroke() {
        _uiState.update { state ->
            val pts = state.activeStrokePoints
            if (pts.isEmpty()) {
                return@update state.copy(activeStrokePoints = emptyList())
            }
            val action: MaskAction = when (state.activeTool) {
                EditorTool.CIRCLE_FILL -> {
                    if (pts.size >= 3) {
                        MaskAction.FilledLoop(pts)
                    } else {
                        MaskAction.BrushStroke(pts, state.brushSizeRatio)
                    }
                }
                else -> MaskAction.BrushStroke(pts, state.brushSizeRatio)
            }
            state.copy(
                maskActions = state.maskActions + action,
                activeStrokePoints = emptyList()
            )
        }
    }

    fun selectObjectAt(point: NormalizedPoint) {
        val current = _uiState.value.currentBitmap ?: return
        if (_uiState.value.isSelectingObject || _uiState.value.isProcessing) return

        viewModelScope.launch {
            _uiState.update { it.copy(isSelectingObject = true) }
            val maskBitmap = autoSelector.selectObjectAt(current, point.x, point.y)
            _uiState.update { state ->
                if (maskBitmap != null) {
                    state.copy(
                        maskActions = state.maskActions + MaskAction.AutoMask(maskBitmap),
                        isSelectingObject = false
                    )
                } else {
                    state.copy(
                        isSelectingObject = false,
                        statusMessage = "No object found there — try Brush or Circle Fill"
                    )
                }
            }
        }
    }

    fun undo() {
        val state = _uiState.value
        if (state.maskActions.isNotEmpty()) {
            _uiState.update { it.copy(maskActions = it.maskActions.dropLast(1)) }
        } else if (bitmapUndoStack.isNotEmpty()) {
            val previous = bitmapUndoStack.removeLast()
            autoSelector.clearCache()
            _uiState.update {
                it.copy(
                    currentBitmap = previous,
                    canUndoBitmap = bitmapUndoStack.isNotEmpty()
                )
            }
        }
    }

    fun clearMask() {
        _uiState.update { it.copy(maskActions = emptyList(), activeStrokePoints = emptyList()) }
    }

    fun removeObject() {
        val state = _uiState.value
        val source = state.currentBitmap ?: return
        if (state.maskActions.isEmpty() || state.isProcessing) return

        val videoInfo = state.videoInfo
        if (videoInfo != null) {
            processVideoRemoval(videoInfo, source, state)
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(isProcessing = true, processingProgress = 0.05f, processingDetail = null)
            }

            val maskBitmap = withContext(Dispatchers.Default) {
                renderMaskBitmap(source.width, source.height, state.maskActions)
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
                autoSelector.clearCache()
                _uiState.update {
                    it.copy(
                        currentBitmap = outputBitmap,
                        maskActions = emptyList(),
                        activeStrokePoints = emptyList(),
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
                        processingDetail = null,
                        statusMessage = "Inpainting failed: ${err.message ?: "Unknown error"}"
                    )
                }
            }
        }
    }

    private fun processVideoRemoval(
        videoInfo: VideoInfo,
        previewFrame: Bitmap,
        state: ObjectRemoverUiState
    ) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isProcessing = true,
                    processingProgress = 0.01f,
                    processingDetail = "Preparing video..."
                )
            }

            val maskBitmap = withContext(Dispatchers.Default) {
                renderMaskBitmap(previewFrame.width, previewFrame.height, state.maskActions)
            }

            val engine = if (state.engineType == EngineType.ONNX_AI && state.modelStatus.isAvailable) {
                onnxEngine
            } else {
                fastLocalEngine
            }

            val outDir = File(getApplication<Application>().cacheDir, "video_out").apply { mkdirs() }
            val outFile = File(outDir, "ObjectRemover_${System.currentTimeMillis()}.mp4")

            val result = videoRemover.processVideo(
                videoInfo = videoInfo,
                maskBitmap = maskBitmap,
                engine = engine,
                outputFile = outFile
            ) { currentFrame, totalFrames ->
                _uiState.update {
                    it.copy(
                        processingProgress = currentFrame.toFloat() / totalFrames.coerceAtLeast(1),
                        processingDetail = "Frame $currentFrame / $totalFrames"
                    )
                }
            }

            maskBitmap.recycle()

            result.onSuccess { file ->
                val saved = withContext(Dispatchers.IO) {
                    writeVideoToMediaStore(file)
                }
                file.delete()
                _uiState.update {
                    it.copy(
                        isProcessing = false,
                        processingProgress = 0f,
                        processingDetail = null,
                        statusMessage = if (saved) {
                            "Video saved to Movies/ObjectRemover"
                        } else {
                            "Video processed, but failed to save to Gallery"
                        }
                    )
                }
            }.onFailure { err ->
                outFile.delete()
                _uiState.update {
                    it.copy(
                        isProcessing = false,
                        processingProgress = 0f,
                        processingDetail = null,
                        statusMessage = "Video failed: ${err.message ?: "Unknown error"}"
                    )
                }
            }
        }
    }

    private fun writeVideoToMediaStore(videoFile: File): Boolean {
        val resolver = getApplication<Application>().contentResolver
        val filename = "ObjectRemover_${System.currentTimeMillis()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, filename)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MOVIES}/ObjectRemover"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false

        return try {
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(videoFile).use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            } ?: return false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            true
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            false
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

    private fun renderMaskBitmap(width: Int, height: Int, actions: List<MaskAction>): Bitmap {
        val mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(mask)
        canvas.drawColor(Color.TRANSPARENT)

        val minDim = minOf(width, height).toFloat()
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        for (action in actions) {
            when (action) {
                is MaskAction.BrushStroke -> {
                    if (action.points.isEmpty()) continue
                    val strokePx = (action.brushRadiusRatio * minDim) * 2f
                    strokePaint.strokeWidth = strokePx
                    if (action.points.size == 1) {
                        val pt = action.points[0]
                        canvas.drawCircle(pt.x * width, pt.y * height, strokePx * 0.5f, fillPaint)
                    } else {
                        val path = Path().apply {
                            moveTo(action.points[0].x * width, action.points[0].y * height)
                            for (i in 1 until action.points.size) {
                                lineTo(action.points[i].x * width, action.points[i].y * height)
                            }
                        }
                        canvas.drawPath(path, strokePaint)
                    }
                }
                is MaskAction.FilledLoop -> {
                    if (action.points.size < 3) continue
                    val path = Path().apply {
                        moveTo(action.points[0].x * width, action.points[0].y * height)
                        for (i in 1 until action.points.size) {
                            lineTo(action.points[i].x * width, action.points[i].y * height)
                        }
                        close()
                    }
                    canvas.drawPath(path, fillPaint)
                }
                is MaskAction.AutoMask -> {
                    canvas.drawBitmap(action.maskBitmap, 0f, 0f, null)
                }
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
        autoSelector.close()
    }
}
