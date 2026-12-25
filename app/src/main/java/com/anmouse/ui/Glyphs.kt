package com.anmouse.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke

/**
 * Hand-drawn 24x24 vector glyphs. Keeping them in Compose Canvas code avoids a
 * large icon dependency and keeps the APK small.
 */

@Composable
fun MouseGlyph(color: Color, modifier: Modifier = Modifier, strokeWidth: Float = 1.8f) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        val stroke = Stroke(width = strokeWidth * u, cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Body outline
        drawRoundRect(
            color = color,
            topLeft = Offset(6.5f * u, 2.5f * u),
            size = Size(11f * u, 19f * u),
            cornerRadius = CornerRadius(5.5f * u, 5.5f * u),
            style = stroke
        )
        // Button split line
        drawLine(color, Offset(12f * u, 2.5f * u), Offset(12f * u, 10f * u), stroke.width, StrokeCap.Round)
        drawLine(color, Offset(6.5f * u, 10f * u), Offset(17.5f * u, 10f * u), stroke.width, StrokeCap.Round)
        // Scroll wheel
        drawRoundRect(
            color = color,
            topLeft = Offset(10.8f * u, 4.4f * u),
            size = Size(2.4f * u, 3.8f * u),
            cornerRadius = CornerRadius(1.2f * u, 1.2f * u),
            style = stroke
        )
    }
}

@Composable
fun BluetoothGlyph(color: Color, modifier: Modifier = Modifier, strokeWidth: Float = 1.9f) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        val path = Path().apply {
            moveTo(17.7f * u, 7.7f * u)
            lineTo(12f * u, 2f * u)
            lineTo(11f * u, 2f * u)
            lineTo(11f * u, 9.6f * u)
            lineTo(6.4f * u, 5f * u)
            lineTo(5f * u, 6.4f * u)
            lineTo(10.6f * u, 12f * u)
            lineTo(5f * u, 17.6f * u)
            lineTo(6.4f * u, 19f * u)
            lineTo(11f * u, 14.4f * u)
            lineTo(11f * u, 22f * u)
            lineTo(12f * u, 22f * u)
            lineTo(17.7f * u, 16.3f * u)
            lineTo(13.4f * u, 12f * u)
            close()
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = strokeWidth * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
fun PlayGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        val path = Path().apply {
            moveTo(8f * u, 5f * u)
            lineTo(19f * u, 12f * u)
            lineTo(8f * u, 19f * u)
            close()
        }
        drawPath(path, color)
    }
}

@Composable
fun CheckGlyph(color: Color, modifier: Modifier = Modifier, strokeWidth: Float = 2.4f) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        val path = Path().apply {
            moveTo(5f * u, 12.5f * u)
            lineTo(10f * u, 17.5f * u)
            lineTo(19f * u, 7.5f * u)
        }
        drawPath(
            path,
            color,
            style = Stroke(width = strokeWidth * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
fun PlusGlyph(color: Color, modifier: Modifier = Modifier, strokeWidth: Float = 2.2f) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        val w = strokeWidth * u
        drawLine(color, Offset(12f * u, 5f * u), Offset(12f * u, 19f * u), w, StrokeCap.Round)
        drawLine(color, Offset(5f * u, 12f * u), Offset(19f * u, 12f * u), w, StrokeCap.Round)
    }
}

@Composable
fun ChevronRightGlyph(color: Color, modifier: Modifier = Modifier, strokeWidth: Float = 2.0f) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        val path = Path().apply {
            moveTo(9.5f * u, 5.5f * u)
            lineTo(16f * u, 12f * u)
            lineTo(9.5f * u, 18.5f * u)
        }
        drawPath(
            path,
            color,
            style = Stroke(width = strokeWidth * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
fun SearchGlyph(color: Color, modifier: Modifier = Modifier, strokeWidth: Float = 2.0f) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        val stroke = Stroke(width = strokeWidth * u, cap = StrokeCap.Round)
        drawCircle(color, radius = 6.2f * u, center = Offset(10.5f * u, 10.5f * u), style = stroke)
        drawLine(color, Offset(15.2f * u, 15.2f * u), Offset(20f * u, 20f * u), stroke.width, StrokeCap.Round)
    }
}

@Composable
fun StopGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        drawRoundRect(
            color = color,
            topLeft = Offset(6.5f * u, 6.5f * u),
            size = Size(11f * u, 11f * u),
            cornerRadius = CornerRadius(2.6f * u, 2.6f * u)
        )
    }
}

@Composable
fun LaptopGlyph(color: Color, modifier: Modifier = Modifier, strokeWidth: Float = 1.8f) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        val stroke = Stroke(width = strokeWidth * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(
            color = color,
            topLeft = Offset(4f * u, 4.5f * u),
            size = Size(16f * u, 11f * u),
            cornerRadius = CornerRadius(2f * u, 2f * u),
            style = stroke
        )
        val base = Path().apply {
            moveTo(2f * u, 19.5f * u)
            lineTo(22f * u, 19.5f * u)
            lineTo(20f * u, 16f * u)
            lineTo(4f * u, 16f * u)
            close()
        }
        drawPath(base, color, style = stroke)
    }
}

@Composable
fun EyeGlyph(color: Color, modifier: Modifier = Modifier, strokeWidth: Float = 1.8f) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        val stroke = Stroke(width = strokeWidth * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val eye = Path().apply {
            moveTo(2.5f * u, 12f * u)
            cubicTo(6f * u, 5.5f * u, 18f * u, 5.5f * u, 21.5f * u, 12f * u)
            cubicTo(18f * u, 18.5f * u, 6f * u, 18.5f * u, 2.5f * u, 12f * u)
            close()
        }
        drawPath(eye, color, style = stroke)
        drawCircle(color, radius = 3.2f * u, center = Offset(12f * u, 12f * u), style = stroke)
    }
}

@Composable
fun ArrowRightGlyph(color: Color, modifier: Modifier = Modifier, strokeWidth: Float = 2.0f) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        val stroke = Stroke(width = strokeWidth * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawLine(color, Offset(4f * u, 12f * u), Offset(20f * u, 12f * u), stroke.width, StrokeCap.Round)
        val head = Path().apply {
            moveTo(14f * u, 6f * u)
            lineTo(20f * u, 12f * u)
            lineTo(14f * u, 18f * u)
        }
        drawPath(head, color, style = stroke)
    }
}

@Composable
fun RefreshGlyph(color: Color, modifier: Modifier = Modifier, strokeWidth: Float = 2.0f) {
    Canvas(modifier = modifier) {
        val u = size.width / 24f
        val stroke = Stroke(width = strokeWidth * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawArc(
            color = color,
            startAngle = -50f,
            sweepAngle = 300f,
            useCenter = false,
            topLeft = Offset(4f * u, 4f * u),
            size = Size(16f * u, 16f * u),
            style = stroke
        )
        val head = Path().apply {
            moveTo(17.2f * u, 3.2f * u)
            lineTo(20.2f * u, 6.2f * u)
            lineTo(16.2f * u, 7.6f * u)
        }
        drawPath(head, color, style = stroke)
    }
}
