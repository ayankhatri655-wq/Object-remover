package com.ayan.objectremover.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
fun EditorCanvas(
    bitmap: Bitmap,
    maskActions: List<MaskAction>,
    activeStrokePoints: List<NormalizedPoint>,
    brushSizeRatio: Float,
    isAdjustingBrushSize: Boolean,
    activeTool: EditorTool,
    showMaskOverlay: Boolean,
    onStrokeStart: (NormalizedPoint) -> Unit,
    onStrokeDrag: (NormalizedPoint) -> Unit,
    onStrokeEnd: () -> Unit,
    onStrokeCancel: () -> Unit,
    onAutoSelectTap: (NormalizedPoint) -> Unit,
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

    fun screenToNormalizedPoint(screenPos: Offset): NormalizedPoint? {
        val rect = imageRect ?: return null
        val centerX = containerSize.width * 0.5f
        val centerY = containerSize.height * 0.5f
        val unscaledX = centerX + (screenPos.x - centerX - offset.x) / scale
        val unscaledY = centerY + (screenPos.y - centerY - offset.y) / scale
        val nx = ((unscaledX - rect.left) / rect.width).coerceIn(0f, 1f)
        val ny = ((unscaledY - rect.top) / rect.height).coerceIn(0f, 1f)
        return NormalizedPoint(nx, ny)
    }

    fun clampOffset(candidate: Offset, currentScale: Float): Offset {
        if (currentScale <= 1.01f) return Offset.Zero
        val rect = imageRect ?: return Offset.Zero
        val maxX = (rect.width * (currentScale - 1f)) * 0.55f + 40f
        val maxY = (rect.height * (currentScale - 1f)) * 0.55f + 40f
        return Offset(
            x = candidate.x.coerceIn(-maxX, maxX),
            y = candidate.y.coerceIn(-maxY, maxY)
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF0A0A0D))
            .onSizeChanged { containerSize = it }
            .pointerInput(imageRect, activeTool) {
                awaitEachGesture {
                    val firstDown = awaitFirstDown(requireUnconsumed = false)
                    val startPos = firstDown.position
                    var isMultiTouch = false
                    var movedBeyondTap = false
                    var strokeStarted = false

                    while (true) {
                        val event = awaitPointerEvent()
                        val pressedChanges = event.changes.filter { it.pressed }

                        if (pressedChanges.isEmpty()) {
                            if (!isMultiTouch) {
                                if (activeTool == EditorTool.AUTO_SELECT && !movedBeyondTap) {
                                    screenToNormalizedPoint(startPos)?.let(onAutoSelectTap)
                                } else if (strokeStarted) {
                                    onStrokeEnd()
                                }
                            }
                            break
                        }

                        if (pressedChanges.size >= 2) {
                            if (!isMultiTouch) {
                                isMultiTouch = true
                                if (strokeStarted) {
                                    onStrokeCancel()
                                    strokeStarted = false
                                }
                            }
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val newScale = (scale * zoomChange).coerceIn(1f, 6f)
                            scale = newScale
                            offset = clampOffset(offset + panChange, newScale)
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        } else if (!isMultiTouch && activeTool != EditorTool.AUTO_SELECT) {
                            val change = pressedChanges.first()
                            val dist = (change.position - startPos).getDistance()
                            if (dist > 6f) movedBeyondTap = true

                            if (!strokeStarted) {
                                strokeStarted = true
                                screenToNormalizedPoint(startPos)?.let(onStrokeStart)
                            }
                            if (change.positionChanged()) {
                                screenToNormalizedPoint(change.position)?.let(onStrokeDrag)
                                change.consume()
                            }
                        } else if (!isMultiTouch && activeTool == EditorTool.AUTO_SELECT) {
                            val change = pressedChanges.first()
                            if ((change.position - startPos).getDistance() > 18f) {
                                movedBeyondTap = true
                            }
                        }
                    }
                }
            }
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
                val maskTint = ColorFilter.tint(maskColor)

                for (action in maskActions) {
                    when (action) {
                        is MaskAction.BrushStroke -> {
                            drawBrushStroke(action.points, action.brushRadiusRatio * minDim * 2f, rect, maskColor)
                        }
                        is MaskAction.FilledLoop -> {
                            drawFilledLoop(action.points, rect, maskColor, previewOnly = false)
                        }
                        is MaskAction.AutoMask -> {
                            drawImage(
                                image = action.maskBitmap.asImageBitmap(),
                                dstOffset = IntOffset(rect.left.roundToInt(), rect.top.roundToInt()),
                                dstSize = IntSize(rect.width.roundToInt(), rect.height.roundToInt()),
                                colorFilter = maskTint
                            )
                        }
                    }
                }

                if (activeStrokePoints.isNotEmpty()) {
                    if (activeTool == EditorTool.CIRCLE_FILL) {
                        drawFilledLoop(activeStrokePoints, rect, maskColor, previewOnly = true)
                    } else {
                        drawBrushStroke(activeStrokePoints, brushSizeRatio * minDim * 2f, rect, maskColor)
                    }
                }
            }
        }

        // Live brush size preview dot when dragging the brush size slider
        if (isAdjustingBrushSize && imageRect != null) {
            val minDim = min(imageRect.width, imageRect.height)
            val radiusPx = brushSizeRatio * minDim * scale
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width * 0.5f, size.height * 0.5f)
                drawCircle(
                    color = Color(0x88FF3B5C),
                    radius = radiusPx,
                    center = center
                )
                drawCircle(
                    color = Color.White,
                    radius = radiusPx,
                    center = center,
                    style = Stroke(width = 2.dp.toPx())
                )
            }
        }

        // Top-left zoom navigator box when pinched/zoomed in
        if (scale > 1.05f && imageRect != null && containerSize.width > 0) {
            ZoomMinimapBox(
                imageBitmap = imageBitmap,
                bitmapWidth = bitmap.width,
                bitmapHeight = bitmap.height,
                imageRect = imageRect,
                containerSize = containerSize,
                scale = scale,
                offset = offset,
                onResetZoom = {
                    scale = 1f
                    offset = Offset.Zero
                },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
            )
        }
    }
}

@Composable
private fun ZoomMinimapBox(
    imageBitmap: androidx.compose.ui.graphics.ImageBitmap,
    bitmapWidth: Int,
    bitmapHeight: Int,
    imageRect: ImageDrawRect,
    containerSize: IntSize,
    scale: Float,
    offset: Offset,
    onResetZoom: () -> Unit,
    modifier: Modifier = Modifier
) {
    val maxThumbDp = 96.dp
    val aspect = bitmapWidth.toFloat() / bitmapHeight.toFloat()
    val thumbW = if (aspect >= 1f) maxThumbDp else maxThumbDp * aspect
    val thumbH = if (aspect >= 1f) maxThumbDp / aspect else maxThumbDp

    Box(
        modifier = modifier
            .size(thumbW, thumbH)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xCC141418))
            .border(1.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
            .clickable(onClick = onResetZoom)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawImage(
                image = imageBitmap,
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt())
            )

            // Map screen bounds (0..containerWidth, 0..containerHeight) back to normalized [0..1] image coords
            val cx = containerSize.width * 0.5f
            val cy = containerSize.height * 0.5f

            val unscaledLeft = cx + (0f - cx - offset.x) / scale
            val unscaledRight = cx + (containerSize.width - cx - offset.x) / scale
            val unscaledTop = cy + (0f - cy - offset.y) / scale
            val unscaledBottom = cy + (containerSize.height - cy - offset.y) / scale

            val normLeft = ((unscaledLeft - imageRect.left) / imageRect.width).coerceIn(0f, 1f)
            val normRight = ((unscaledRight - imageRect.left) / imageRect.width).coerceIn(0f, 1f)
            val normTop = ((unscaledTop - imageRect.top) / imageRect.height).coerceIn(0f, 1f)
            val normBottom = ((unscaledBottom - imageRect.top) / imageRect.height).coerceIn(0f, 1f)

            val boxLeft = normLeft * size.width
            val boxTop = normTop * size.height
            val boxW = abs(normRight - normLeft) * size.width
            val boxH = abs(normBottom - normTop) * size.height

            drawRect(
                color = Color(0xFFFF3B5C),
                topLeft = Offset(boxLeft, boxTop),
                size = Size(boxW, boxH),
                style = Stroke(width = 2.dp.toPx())
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawBrushStroke(
    points: List<NormalizedPoint>,
    strokePx: Float,
    rect: ImageDrawRect,
    color: Color
) {
    if (points.isEmpty()) return
    if (points.size == 1) {
        val pt = points[0]
        drawCircle(
            color = color,
            radius = strokePx * 0.5f,
            center = Offset(rect.left + pt.x * rect.width, rect.top + pt.y * rect.height)
        )
    } else {
        val path = Path().apply {
            moveTo(rect.left + points[0].x * rect.width, rect.top + points[0].y * rect.height)
            for (i in 1 until points.size) {
                lineTo(rect.left + points[i].x * rect.width, rect.top + points[i].y * rect.height)
            }
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawFilledLoop(
    points: List<NormalizedPoint>,
    rect: ImageDrawRect,
    color: Color,
    previewOnly: Boolean
) {
    if (points.size < 2) return
    val path = Path().apply {
        moveTo(rect.left + points[0].x * rect.width, rect.top + points[0].y * rect.height)
        for (i in 1 until points.size) {
            lineTo(rect.left + points[i].x * rect.width, rect.top + points[i].y * rect.height)
        }
        if (!previewOnly) close()
    }
    if (previewOnly) {
        drawPath(
            path = path,
            color = Color.White,
            style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
        if (points.size >= 3) {
            val closed = Path().apply {
                addPath(path)
                close()
            }
            drawPath(path = closed, color = color.copy(alpha = 0.35f), style = Fill)
        }
    } else {
        drawPath(path = path, color = color, style = Fill)
    }
}

private data class ImageDrawRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
)
