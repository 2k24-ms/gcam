package com.gcam.pro.ui.components

import android.graphics.RectF
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gcam.pro.model.FocusIndicatorState
import com.gcam.pro.model.GridMode
import kotlin.math.roundToInt

@Composable
fun ViewfinderOverlay(
    gridMode: GridMode,
    showLeveler: Boolean,
    rollDegrees: Float,
    isLevel: Boolean,
    showHistogram: Boolean,
    histogramBins: List<Float>,
    facesNormalized: List<RectF>,
    focusIndicator: FocusIndicatorState,
    currentIso: Int,
    currentExposureNs: Long,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxSize()) {
        // Composition Grid + Face Detection + Horizon Leveler
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            // Grid lines
            val gridColor = Color.White.copy(alpha = 0.28f)
            when (gridMode) {
                GridMode.NONE -> Unit
                GridMode.GRID_3X3 -> {
                    for (i in 1..2) {
                        val x = w * i / 3f
                        val y = h * i / 3f
                        drawLine(gridColor, Offset(x, 0f), Offset(x, h), strokeWidth = 1.dp.toPx())
                        drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
                    }
                }
                GridMode.GRID_4X4 -> {
                    for (i in 1..3) {
                        val x = w * i / 4f
                        val y = h * i / 4f
                        drawLine(gridColor, Offset(x, 0f), Offset(x, h), strokeWidth = 1.dp.toPx())
                        drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
                    }
                }
                GridMode.GOLDEN_RATIO -> {
                    val phi1 = 0.382f
                    val phi2 = 0.618f
                    drawLine(gridColor, Offset(w * phi1, 0f), Offset(w * phi1, h), strokeWidth = 1.dp.toPx())
                    drawLine(gridColor, Offset(w * phi2, 0f), Offset(w * phi2, h), strokeWidth = 1.dp.toPx())
                    drawLine(gridColor, Offset(0f, h * phi1), Offset(w, h * phi1), strokeWidth = 1.dp.toPx())
                    drawLine(gridColor, Offset(0f, h * phi2), Offset(w, h * phi2), strokeWidth = 1.dp.toPx())
                }
            }

            // Face detection overlays
            val faceColor = Color(0xFFFDD663).copy(alpha = 0.75f)
            facesNormalized.forEach { face ->
                val left = (1f - face.bottom) * w
                val top = face.left * h
                val rectW = face.height() * w
                val rectH = face.width() * h
                if (rectW > 20f && rectH > 20f) {
                    drawRect(
                        color = faceColor,
                        topLeft = Offset(left.coerceIn(0f, w), top.coerceIn(0f, h)),
                        size = Size(rectW.coerceAtMost(w), rectH.coerceAtMost(h)),
                        style = Stroke(width = 1.5.dp.toPx())
                    )
                }
            }

            // Horizon Leveler HUD
            if (showLeveler) {
                val center = Offset(w / 2f, h / 2f)
                val levelColor = if (isLevel) Color(0xFF81C995) else Color.White.copy(alpha = 0.78f)
                val barHalf = 46.dp.toPx()

                // Fixed reference wings
                drawLine(
                    color = levelColor.copy(alpha = 0.45f),
                    start = Offset(center.x - barHalf - 18.dp.toPx(), center.y),
                    end = Offset(center.x - barHalf - 4.dp.toPx(), center.y),
                    strokeWidth = 2.dp.toPx()
                )
                drawLine(
                    color = levelColor.copy(alpha = 0.45f),
                    start = Offset(center.x + barHalf + 4.dp.toPx(), center.y),
                    end = Offset(center.x + barHalf + 18.dp.toPx(), center.y),
                    strokeWidth = 2.dp.toPx()
                )

                // Rotating horizon line
                rotate(degrees = -rollDegrees.coerceIn(-45f, 45f), pivot = center) {
                    drawLine(
                        color = levelColor,
                        start = Offset(center.x - barHalf, center.y),
                        end = Offset(center.x + barHalf, center.y),
                        strokeWidth = if (isLevel) 2.5.dp.toPx() else 1.8.dp.toPx()
                    )
                }
            }
        }

        // Live Luminance Histogram + Exposure Telemetry HUD (Top-Right)
        if (showHistogram) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 12.dp, end = 12.dp)
                    .background(Color.Black.copy(alpha = 0.48f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.End
            ) {
                Canvas(
                    modifier = Modifier
                        .width(92.dp)
                        .height(34.dp)
                ) {
                    if (histogramBins.isEmpty()) return@Canvas
                    val stepX = size.width / histogramBins.size
                    val path = Path().apply {
                        moveTo(0f, size.height)
                        histogramBins.forEachIndexed { idx, value ->
                            val x = idx * stepX + stepX / 2f
                            val y = size.height * (1f - value.coerceIn(0f, 1f))
                            lineTo(x, y)
                        }
                        lineTo(size.width, size.height)
                        close()
                    }
                    drawPath(path, color = Color(0xFFA8C7FA).copy(alpha = 0.55f))
                }
                Text(
                    text = "ISO $currentIso  ${formatShutterShort(currentExposureNs)}",
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        // Tap-to-Focus / Long-Press AF Lock Ring
        AnimatedVisibility(
            visible = focusIndicator.visible,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            val ringPx = with(LocalDensity.current) { 72.dp.toPx() }
            val accent = if (focusIndicator.isLocked) Color(0xFFFDD663) else MaterialTheme.colorScheme.tertiary
            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (focusIndicator.x - ringPx / 2f).roundToInt(),
                            (focusIndicator.y - ringPx / 2f).roundToInt()
                        )
                    },
                contentAlignment = Alignment.TopCenter
            ) {
                Canvas(modifier = Modifier.size(72.dp)) {
                    drawCircle(
                        color = accent,
                        radius = size.minDimension / 2f - 4.dp.toPx(),
                        style = Stroke(width = if (focusIndicator.isLocked) 3.dp.toPx() else 2.dp.toPx())
                    )
                    drawCircle(
                        color = accent.copy(alpha = 0.85f),
                        radius = if (focusIndicator.isLocked) 4.dp.toPx() else 3.dp.toPx()
                    )
                }
                if (focusIndicator.isLocked) {
                    Text(
                        text = "AF LOCKED",
                        color = Color.Black,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .padding(top = 74.dp)
                            .background(accent, RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }
}

fun formatShutterShort(ns: Long): String {
    if (ns <= 0L) return "Auto"
    val sec = ns / 1_000_000_000.0
    return if (sec >= 0.5) {
        String.format(java.util.Locale.US, "%.1fs", sec)
    } else {
        val denom = (1_000_000_000.0 / ns).roundToInt().coerceAtLeast(1)
        "1/${denom}s"
    }
}
