package com.ayan.objectremover.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
fun EditorCanvas(
    bitmap: Bitmap,
    strokes: List<MaskStroke>,
    activeStroke: MaskStroke?,
    activeTool: EditorTool,
    showMaskOverlay: Boolean,
    onStrokeStart: (NormalizedPoint) -> Unit,
    onStrokeDrag: (NormalizedPoint) -> Unit,
    onStrokeEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }

    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    val imageRect = remember(containerSize, bitmap.width, bitmap.height) {
        if (containerSize.width == 0 || containerSize.height == 0) {
            null
        } else {
            val viewW = containerSize.width.toFloat()
            val viewH = containerSize.height.toFloat()
            val imgAspect = bitmap.width.toFloat() / bitmap.height.toFloat()
            val viewAspect = viewW / viewH

            val drawW: Float
            val drawH: Float
            if (imgAspect > viewAspect) {
                drawW = viewW
                drawH = viewW / imgAspect
            } else {
                drawH = viewH
                drawW = viewH * imgAspect
            }
            val left = (viewW - drawW) / 2f
            val top = (viewH - drawH) / 2f
            ImageDrawRect(left, top, drawW, drawH)
        }
    }

    fun toNormalizedPoint(pos: Offset): NormalizedPoint? {
        val rect = imageRect ?: return null
        val nx = ((pos.x - rect.left) / rect.width).coerceIn(0f, 1f)
        val ny = ((pos.y - rect.top) / rect.height).coerceIn(0f, 1f)
        return NormalizedPoint(nx, ny)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF0A0A0D))
            .onSizeChanged { containerSize = it }
            .then(
                if (activeTool == EditorTool.PAN_ZOOM) {
                    Modifier.pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val newScale = (scale * zoom).coerceIn(1f, 5f)
                            scale = newScale
                            offset = if (newScale <= 1.01f) Offset.Zero else offset + pan
                        }
                    }
                } else {
                    Modifier.pointerInput(imageRect) {
                        detectDragGestures(
                            onDragStart = { startOffset ->
                                toNormalizedPoint(startOffset)?.let(onStrokeStart)
                            },
                            onDrag = { change, _ ->
                                change.consume()
                                toNormalizedPoint(change.position)?.let(onStrokeDrag)
                            },
                            onDragEnd = { onStrokeEnd() },
                            onDragCancel = { onStrokeEnd() }
                        )
                    }
                }
            )
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y
                )
        ) {
            val rect = imageRect ?: return@Canvas

            drawImage(
                image = imageBitmap,
                dstOffset = IntOffset(rect.left.roundToInt(), rect.top.roundToInt()),
                dstSize = IntSize(rect.width.roundToInt(), rect.height.roundToInt())
            )

            if (showMaskOverlay) {
                val minDim = min(rect.width, rect.height)
                val maskColor = Color(0x99FF3B5C)
                val allStrokes = if (activeStroke != null) strokes + activeStroke else strokes

                for (stroke in allStrokes) {
                    if (stroke.points.isEmpty()) continue
                    val strokePx = stroke.brushRadiusRatio * minDim * 2f

                    if (stroke.points.size == 1) {
                        val pt = stroke.points[0]
                        drawCircle(
                            color = maskColor,
                            radius = strokePx * 0.5f,
                            center = Offset(
                                rect.left + pt.x * rect.width,
                                rect.top + pt.y * rect.height
                            )
                        )
                    } else {
                        val path = Path().apply {
                            val first = stroke.points[0]
                            moveTo(rect.left + first.x * rect.width, rect.top + first.y * rect.height)
                            for (i in 1 until stroke.points.size) {
                                val p = stroke.points[i]
                                lineTo(rect.left + p.x * rect.width, rect.top + p.y * rect.height)
                            }
                        }
                        drawPath(
                            path = path,
                            color = maskColor,
                            style = Stroke(
                                width = strokePx,
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round
                            )
                        )
                    }
                }
            }
        }
    }
}

private data class ImageDrawRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
)
