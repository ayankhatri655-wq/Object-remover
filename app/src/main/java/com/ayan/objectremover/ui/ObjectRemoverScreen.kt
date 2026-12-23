package com.ayan.objectremover.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ayan.objectremover.inpaint.EngineType

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ObjectRemoverScreen(
    viewModel: ObjectRemoverViewModel = viewModel()
) {
    val state by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    var showModelDialog by remember { mutableStateOf(false) }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) viewModel.loadImage(uri)
    }

    val modelFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.importOnnxModel(uri)
    }

    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearStatusMessage()
    }

    if (showModelDialog) {
        ModelSettingsDialog(
            engineType = state.engineType,
            modelStatus = state.modelStatus,
            isDownloading = state.isDownloadingModel,
            downloadProgress = state.modelDownloadProgress,
            onSelectEngine = viewModel::setEngineType,
            onImportOnnxFile = { modelFilePicker.launch(arrayOf("*/*")) },
            onDownloadFromUrl = viewModel::downloadOnnxModel,
            onDeleteLocalModel = viewModel::deleteLocalModel,
            onDismiss = { showModelDialog = false }
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("Object Remover") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                actions = {
                    IconButton(onClick = { showModelDialog = true }) {
                        Icon(Icons.Default.Tune, contentDescription = "Engine Settings")
                    }
                    if (state.currentBitmap != null) {
                        IconButton(
                            onClick = {
                                photoPicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            }
                        ) {
                            Icon(Icons.Default.PhotoLibrary, contentDescription = "Change Photo")
                        }
                        IconButton(
                            onClick = viewModel::undo,
                            enabled = state.strokes.isNotEmpty() || state.canUndoBitmap
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo")
                        }
                        IconButton(
                            onClick = viewModel::saveToGallery,
                            enabled = !state.isProcessing
                        ) {
                            Icon(Icons.Default.Download, contentDescription = "Save")
                        }
                    }
                }
            )
        },
        bottomBar = {
            if (state.currentBitmap != null) {
                EditorBottomBar(
                    state = state,
                    onBrushSizeChange = viewModel::setBrushSizeRatio,
                    onToolChange = viewModel::setActiveTool,
                    onClearMask = viewModel::clearMask,
                    onRemoveObject = viewModel::removeObject,
                    onCompareChange = viewModel::setComparingOriginal,
                    onOpenModelSettings = { showModelDialog = true }
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val displayBitmap = if (state.isComparingOriginal) {
                state.originalBitmap
            } else {
                state.currentBitmap
            }

            if (displayBitmap == null) {
                EmptyPhotoState(
                    onPickPhoto = {
                        photoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    onOpenModelSettings = { showModelDialog = true }
                )
            } else {
                EditorCanvas(
                    bitmap = displayBitmap,
                    strokes = state.strokes,
                    activeStroke = state.activeStroke,
                    activeTool = state.activeTool,
                    showMaskOverlay = !state.isComparingOriginal,
                    onStrokeStart = viewModel::startStroke,
                    onStrokeDrag = viewModel::appendStrokePoint,
                    onStrokeEnd = viewModel::finishStroke
                )

                if (state.isProcessing) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp)
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(20.dp)
                        ) {
                            CircularProgressIndicator(
                                progress = { state.processingProgress },
                                modifier = Modifier.size(44.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text("Removing object...", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyPhotoState(
    onPickPhoto: () -> Unit,
    onOpenModelSettings: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Default.AutoFixHigh,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(64.dp)
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = "On-Device Object Remover",
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Pick a photo, brush over any unwanted object, and erase it privately on your device.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(onClick = onPickPhoto) {
            Icon(Icons.Default.PhotoLibrary, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Select Photo")
        }
        Spacer(modifier = Modifier.height(12.dp))
        OutlinedButton(onClick = onOpenModelSettings) {
            Icon(Icons.Default.Tune, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("AI Model Settings")
        }
    }
}

@Composable
private fun EditorBottomBar(
    state: ObjectRemoverUiState,
    onBrushSizeChange: (Float) -> Unit,
    onToolChange: (EditorTool) -> Unit,
    onClearMask: () -> Unit,
    onRemoveObject: () -> Unit,
    onCompareChange: (Boolean) -> Unit,
    onOpenModelSettings: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            if (state.isProcessing) {
                LinearProgressIndicator(
                    progress = { state.processingProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Brush", style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = state.brushSizeRatio,
                    onValueChange = onBrushSizeChange,
                    valueRange = 0.01f..0.12f,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 12.dp)
                )
                AssistChip(
                    onClick = onOpenModelSettings,
                    label = {
                        Text(
                            if (state.engineType == EngineType.ONNX_AI) "ONNX AI" else "Fast Local",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                FilledTonalIconButton(
                    onClick = {
                        onToolChange(
                            if (state.activeTool == EditorTool.BRUSH) EditorTool.PAN_ZOOM
                            else EditorTool.BRUSH
                        )
                    }
                ) {
                    Icon(
                        imageVector = if (state.activeTool == EditorTool.BRUSH) {
                            Icons.Default.Brush
                        } else {
                            Icons.Default.PanTool
                        },
                        contentDescription = "Toggle Brush / Pan"
                    )
                }

                IconButton(
                    onClick = onClearMask,
                    enabled = state.strokes.isNotEmpty()
                ) {
                    Icon(Icons.Default.Clear, contentDescription = "Clear Mask")
                }

                Box(
                    modifier = Modifier
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    onCompareChange(true)
                                    tryAwaitRelease()
                                    onCompareChange(false)
                                }
                            )
                        }
                        .padding(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Compare,
                        contentDescription = "Hold to Compare",
                        tint = if (state.isComparingOriginal) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                Button(
                    onClick = onRemoveObject,
                    enabled = state.strokes.isNotEmpty() && !state.isProcessing
                ) {
                    Icon(Icons.Default.AutoFixHigh, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Remove")
                }
            }
        }
    }
}
