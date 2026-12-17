package io.github.jackwener.dsh.core.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
 *  dark mode renders white. The glyph is sized in layout (never scaled via
 *  graphicsLayer, which rasterises then upscales = blurry and overflowing
 *  into the label). Unknown vendors / text-only marks (MiMo) get a letter
 *  badge. [iconSize] is the fixed layout box; the glyph sits inside it. */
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
        "space" in key && "bunny" in key -> R.drawable.brand_spacebunny
        "mimo" in key || "xiaomi" in key -> R.drawable.brand_xiaomimimo
        "doubao" in key -> R.drawable.brand_doubao
        "ernie" in key || "baidu" in key || "wenxin" in key -> R.drawable.brand_baidu
        "spark" in key || "iflytek" in key -> R.drawable.brand_spark
        "baichuan" in key -> R.drawable.brand_baichuan
        Regex("(^|[^a-z])yi([^a-z]|$)").containsMatchIn(key) -> R.drawable.brand_yi
        else -> null
    }
    // Hi-res PNG glyphs (288px, rendered from the same official SVGs as
    // the approved preview) fill the box like the preview; no shrink.
    val glyph = minOf(iconSize, 19.dp)
    Box(Modifier.size(glyph), contentAlignment = Alignment.Center) {
        when {
            // Official whale is wider than tall (57.4x42); keep its aspect.
            res == R.drawable.brand_deepseek -> androidx.compose.foundation.Image(
                androidx.compose.ui.res.painterResource(res), null,
                Modifier.width(glyph * 1.25f).height(glyph * 0.91f),
                colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(c.labelPrimary))
            // Grayscale / two-tone marks: no tint (tint would flatten them).
            // Space-Bunny badge inverts in dark mode so it stays visible.
            res == R.drawable.brand_hunyuan -> androidx.compose.foundation.Image(
                androidx.compose.ui.res.painterResource(res), null, Modifier.size(glyph))
            res == R.drawable.brand_spacebunny || res == R.drawable.brand_kimi -> androidx.compose.foundation.Image(
                androidx.compose.ui.res.painterResource(res), null, Modifier.size(glyph),
                colorFilter = if (c.isDark) androidx.compose.ui.graphics.ColorFilter.colorMatrix(
                    androidx.compose.ui.graphics.ColorMatrix(floatArrayOf(
                        -1f,0f,0f,0f,255f, 0f,-1f,0f,0f,255f, 0f,0f,-1f,0f,255f, 0f,0f,0f,1f,0f))) else null)
            res != null -> androidx.compose.foundation.Image(
                androidx.compose.ui.res.painterResource(res), null, Modifier.size(glyph),
                colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(c.labelPrimary))
            else -> {
                val letter = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"
                Box(
                    Modifier.size(iconSize).clip(RoundedCornerShape(iconSize * 0.28f))
                        .background(c.labelPrimary),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(letter, style = DshType.xs13m, color = if (c.isDark) Color.Black else Color.White, maxLines = 1)
                }
            }
        }
    }
}
