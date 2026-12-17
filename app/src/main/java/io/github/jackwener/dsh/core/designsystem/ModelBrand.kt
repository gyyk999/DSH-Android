package io.github.jackwener.dsh.core.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/** Credit multiplier as the WorkBuddy card prints it: 0.00x / 0.5x / 1x / 2.5x. */
fun formatMultiplier(m: Double): String {
    if (m == 0.0) return "0.00x"
    val t = "%.2f".format(m).trimEnd('0').trimEnd('.')
    return t + "x"
}

fun parseBadgeColor(hex: String?): Color? {
    if (hex.isNullOrBlank()) return null
    return runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrNull()
}

/** Promo/tier label chip (e.g. 限时免费), tinted by the plugin's badge color. */
@Composable
fun ModelBadgeChip(label: String, colorHex: String?) {
    val c = Dsh.colors
    val badgeColor = parseBadgeColor(colorHex)
    val bg = (badgeColor ?: c.error).copy(alpha = 0.12f)
    val fg = badgeColor ?: c.error
    Text(label, Modifier.clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal = 6.dp, vertical = 2.dp),
        style = DshType.xxxs11m, color = fg, maxLines = 1)
}

/** Brand glyph drawn locally per model vendor (no external assets). */
@Composable
fun ModelBrandIcon(id: String, name: String, iconSize: androidx.compose.ui.unit.Dp = 28.dp) {
    val c = Dsh.colors
    val key = (id + " " + name).lowercase()
    val fg = c.labelPrimary
    Box(Modifier.size(iconSize), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(iconSize * 0.857f)) {
            val w = size.width; val h = size.height
            when {
                "deepseek" in key -> { // whale-ish swoosh
                    val p = Path().apply {
                        moveTo(w * 0.08f, h * 0.62f)
                        cubicTo(w * 0.15f, h * 0.30f, w * 0.45f, h * 0.16f, w * 0.68f, h * 0.30f)
                        cubicTo(w * 0.78f, h * 0.18f, w * 0.90f, h * 0.14f, w * 0.94f, h * 0.22f)
                        cubicTo(w * 0.88f, h * 0.38f, w * 0.84f, h * 0.52f, w * 0.72f, h * 0.66f)
                        cubicTo(w * 0.52f, h * 0.90f, w * 0.18f, h * 0.92f, w * 0.08f, h * 0.62f)
                        close()
                    }
                    drawPath(p, fg)
                    drawCircle(Color.White, radius = w * 0.045f, center = Offset(w * 0.66f, h * 0.46f))
                }
                "glm" in key || "zhipu" in key -> { // Z
                    val p = Path().apply {
                        moveTo(w * 0.18f, h * 0.20f); lineTo(w * 0.84f, h * 0.20f)
                        lineTo(w * 0.40f, h * 0.80f); lineTo(w * 0.84f, h * 0.80f)
                    }
                    drawPath(p, fg, style = Stroke(width = w * 0.13f, cap = StrokeCap.Round))
                }
                "minimax" in key -> { // sound bars
                    val heights = listOf(0.35f, 0.65f, 0.45f, 0.80f, 0.55f, 0.35f)
                    heights.forEachIndexed { i, hf ->
                        val x = w * (0.14f + i * 0.145f)
                        drawLine(fg, Offset(x, h * (0.5f - hf / 2)), Offset(x, h * (0.5f + hf / 2)),
                            strokeWidth = w * 0.075f, cap = StrokeCap.Round)
                    }
                }
                "hy" in key || "hunyuan" in key -> { // swirl
                    drawArc(fg, startAngle = -40f, sweepAngle = 280f, useCenter = false,
                        topLeft = Offset(w * 0.10f, h * 0.10f), size = androidx.compose.ui.geometry.Size(w * 0.8f, h * 0.8f),
                        style = Stroke(width = w * 0.14f, cap = StrokeCap.Round))
                    drawCircle(fg, radius = w * 0.11f, center = Offset(w * 0.62f, h * 0.38f))
                }
                "kimi" in key || "moonshot" in key -> { // K
                    drawLine(fg, Offset(w * 0.30f, h * 0.16f), Offset(w * 0.30f, h * 0.84f), strokeWidth = w * 0.13f, cap = StrokeCap.Round)
                    drawLine(fg, Offset(w * 0.78f, h * 0.18f), Offset(w * 0.34f, h * 0.52f), strokeWidth = w * 0.13f, cap = StrokeCap.Round)
                    drawLine(fg, Offset(w * 0.42f, h * 0.46f), Offset(w * 0.80f, h * 0.84f), strokeWidth = w * 0.13f, cap = StrokeCap.Round)
                }
                "qwen" in key || "qw" in key -> { // Q ring
                    drawCircle(fg, radius = w * 0.34f, center = Offset(w * 0.46f, h * 0.46f), style = Stroke(width = w * 0.13f))
                    drawLine(fg, Offset(w * 0.62f, h * 0.62f), Offset(w * 0.86f, h * 0.86f), strokeWidth = w * 0.13f, cap = StrokeCap.Round)
                }
                "gpt" in key || "openai" in key -> { // knot-ish hexagon
                    val p = Path()
                    for (i in 0..5) {
                        val a = Math.toRadians((i * 60 - 90).toDouble())
                        val x = w * 0.5f + (w * 0.36f * Math.cos(a)).toFloat()
                        val y = h * 0.5f + (h * 0.36f * Math.sin(a)).toFloat()
                        if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
                    }
                    p.close()
                    drawPath(p, fg, style = Stroke(width = w * 0.11f))
                    drawCircle(fg, radius = w * 0.10f, center = Offset(w * 0.5f, h * 0.5f))
                }
                "claude" in key -> { // asterisk burst
                    for (i in 0..5) {
                        val a = Math.toRadians((i * 60).toDouble())
                        drawLine(fg, Offset(w * 0.5f, h * 0.5f),
                            Offset(w * 0.5f + (w * 0.38f * Math.cos(a)).toFloat(), h * 0.5f + (h * 0.38f * Math.sin(a)).toFloat()),
                            strokeWidth = w * 0.12f, cap = StrokeCap.Round)
                    }
                }
                "gemini" in key -> { // sparkle
                    val p = Path().apply {
                        moveTo(w * 0.5f, h * 0.06f)
                        quadraticTo(w * 0.56f, h * 0.40f, w * 0.94f, h * 0.5f)
                        quadraticTo(w * 0.56f, h * 0.60f, w * 0.5f, h * 0.94f)
                        quadraticTo(w * 0.44f, h * 0.60f, w * 0.06f, h * 0.5f)
                        quadraticTo(w * 0.44f, h * 0.40f, w * 0.5f, h * 0.06f)
                        close()
                    }
                    drawPath(p, fg)
                }
                "step" in key -> { // steps
                    val p = Path().apply {
                        moveTo(w * 0.14f, h * 0.82f); lineTo(w * 0.42f, h * 0.82f); lineTo(w * 0.42f, h * 0.54f)
                        lineTo(w * 0.68f, h * 0.54f); lineTo(w * 0.68f, h * 0.26f); lineTo(w * 0.90f, h * 0.26f)
                    }
                    drawPath(p, fg, style = Stroke(width = w * 0.13f, cap = StrokeCap.Round))
                }
                "mimo" in key || "xiaomi" in key -> { // M
                    val p = Path().apply {
                        moveTo(w * 0.14f, h * 0.82f); lineTo(w * 0.14f, h * 0.20f); lineTo(w * 0.5f, h * 0.58f)
                        lineTo(w * 0.86f, h * 0.20f); lineTo(w * 0.86f, h * 0.82f)
                    }
                    drawPath(p, fg, style = Stroke(width = w * 0.13f, cap = StrokeCap.Round))
                }
                else -> drawCircle(fg, radius = w * 0.30f, center = Offset(w * 0.5f, h * 0.5f), style = Stroke(width = w * 0.12f))
            }
        }
    }
}
