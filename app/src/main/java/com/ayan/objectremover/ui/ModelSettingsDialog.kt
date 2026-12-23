package com.ayan.objectremover.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ayan.objectremover.inpaint.EngineType
import com.ayan.objectremover.inpaint.ModelManager
import com.ayan.objectremover.inpaint.ModelStatus

@Composable
fun ModelSettingsDialog(
    engineType: EngineType,
    modelStatus: ModelStatus,
    isDownloading: Boolean,
    downloadProgress: Float,
    onSelectEngine: (EngineType) -> Unit,
    onImportOnnxFile: () -> Unit,
    onDownloadFromUrl: (String) -> Unit,
    onDeleteLocalModel: () -> Unit,
    onDismiss: () -> Unit
) {
    var modelUrl by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Inpainting Engine & AI Model") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = modelStatus.sourceLabel + if (modelStatus.sizeMb > 0f) {
                        " (${"%.1f".format(modelStatus.sizeMb)} MB)"
                    } else {
                        ""
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    RadioButton(
                        selected = engineType == EngineType.ONNX_AI,
                        onClick = { onSelectEngine(EngineType.ONNX_AI) },
                        enabled = modelStatus.isAvailable
                    )
                    Column(modifier = Modifier.padding(start = 6.dp)) {
                        Text("ONNX AI (MI-GAN / LaMa)", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            if (modelStatus.isAvailable) "Ready on device" else "Requires a .onnx model file",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    RadioButton(
                        selected = engineType == EngineType.FAST_LOCAL,
                        onClick = { onSelectEngine(EngineType.FAST_LOCAL) }
                    )
                    Column(modifier = Modifier.padding(start = 6.dp)) {
                        Text("Fast Local (Built-in)", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Zero-dependency multi-scale fill",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                if (!modelStatus.isAvailable && !isDownloading) {
                    Button(
                        onClick = { onDownloadFromUrl(ModelManager.RECOMMENDED_LAMA_URL) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Download LaMa AI (208 MB, Best Quality)")
                    }
                    OutlinedButton(
                        onClick = { onDownloadFromUrl(ModelManager.RECOMMENDED_MIGAN_URL) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Download MI-GAN AI (28 MB, Fast)")
                    }
                }

                OutlinedButton(
                    onClick = onImportOnnxFile,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isDownloading
                ) {
                    Text("Import .onnx Model from Storage")
                }

                OutlinedTextField(
                    value = modelUrl,
                    onValueChange = { modelUrl = it },
                    label = { Text("Or paste .onnx download URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isDownloading
                )

                if (isDownloading) {
                    LinearProgressIndicator(
                        progress = { downloadProgress },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else if (modelUrl.isNotBlank()) {
                    Button(
                        onClick = { onDownloadFromUrl(modelUrl) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Download Model")
                    }
                }

                if (modelStatus.isAvailable && modelStatus.modelPath?.startsWith("asset://") != true) {
                    TextButton(onClick = onDeleteLocalModel) {
                        Text("Remove Local ONNX Model", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done")
            }
        }
    )
}
