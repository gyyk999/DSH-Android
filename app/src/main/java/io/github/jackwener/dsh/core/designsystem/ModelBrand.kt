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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import io.github.jackwener.dsh.R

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

/** Official mono brand glyph (LobeHub Icons, MIT), tinted labelPrimary so
 *  dark mode renders white. Unknown vendors fall back to a ring. */
@Composable
fun ModelBrandIcon(id: String, name: String, iconSize: androidx.compose.ui.unit.Dp = 28.dp) {
    val c = Dsh.colors
    val key = (id + " " + name).lowercase()
    val res = when {
        "deepseek" in key -> R.drawable.brand_deepseek
        "glm" in key || "zhipu" in key -> R.drawable.brand_zhipu
        "minimax" in key -> R.drawable.brand_minimax
        "hy" in key || "hunyuan" in key -> R.drawable.brand_hunyuan
        "kimi" in key -> R.drawable.brand_kimi
        "moonshot" in key -> R.drawable.brand_moonshot
        "qwen" in key || "qw" in key -> R.drawable.brand_qwen
        "gpt" in key || "openai" in key -> R.drawable.brand_openai
        "claude" in key -> R.drawable.brand_claude
        "gemini" in key -> R.drawable.brand_gemini
        "step" in key -> R.drawable.brand_stepfun
        "mimo" in key || "xiaomi" in key -> R.drawable.brand_xiaomimimo
        else -> null
    }
    // Optical size per brand so glyphs match the preview's visual weight
    // (wide/short marks like DeepSeek, MiniMax, MiMo shrink in a square box).
    val scale = when (res) {
        R.drawable.brand_deepseek -> 1.12f
        R.drawable.brand_minimax -> 1.08f
        R.drawable.brand_xiaomimimo -> 1.30f
        R.drawable.brand_kimi, R.drawable.brand_zhipu -> 1.05f
        else -> 1f
    }
    Box(Modifier.size(iconSize), contentAlignment = Alignment.Center) {
        if (res == R.drawable.brand_hunyuan) androidx.compose.foundation.Image(
            androidx.compose.ui.res.painterResource(res), null, Modifier.size(iconSize * 0.857f))
        else if (res != null) DIcon(res, Modifier.graphicsLayer(scaleX = scale, scaleY = scale), size = iconSize * 0.857f, tint = c.labelPrimary)
        else Canvas(Modifier.size(iconSize * 0.857f)) {
            drawCircle(c.labelPrimary, radius = size.width * 0.30f,
                center = Offset(size.width / 2, size.height / 2),
                style = Stroke(width = size.width * 0.12f))
        }
    }
}
