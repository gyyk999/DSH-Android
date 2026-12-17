package io.github.jackwener.dsh.feature.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jackwener.dsh.R
import io.github.jackwener.dsh.core.designsystem.BtnSize
import io.github.jackwener.dsh.core.designsystem.BtnVariant
import io.github.jackwener.dsh.core.designsystem.DButton
import io.github.jackwener.dsh.core.designsystem.DCheckbox
import io.github.jackwener.dsh.core.designsystem.DIcon
import io.github.jackwener.dsh.core.designsystem.DInput
import io.github.jackwener.dsh.core.designsystem.Dsh
import io.github.jackwener.dsh.core.designsystem.DshType
import io.github.jackwener.dsh.core.designsystem.FilterPill
import io.github.jackwener.dsh.core.designsystem.Fmt
import io.github.jackwener.dsh.core.designsystem.IconBtn
import io.github.jackwener.dsh.core.designsystem.Radius
import io.github.jackwener.dsh.core.designsystem.SettingsCard
import io.github.jackwener.dsh.core.designsystem.SettingsGroupTitle
import io.github.jackwener.dsh.core.designsystem.SettingsRow
import io.github.jackwener.dsh.core.designsystem.Tag
import io.github.jackwener.dsh.core.designsystem.Tone
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun wbObj(el: kotlinx.serialization.json.JsonElement?) = el as? JsonObject
private fun wbStr(el: kotlinx.serialization.json.JsonElement?, key: String): String? =
    (wbObj(el)?.get(key) as? JsonPrimitive)?.content
private fun wbNum(el: kotlinx.serialization.json.JsonElement?, key: String): Double? =
    (wbObj(el)?.get(key) as? JsonPrimitive)?.content?.toDoubleOrNull()
private fun wbArr(el: kotlinx.serialization.json.JsonElement?, key: String) =
    (wbObj(el)?.get(key) as? JsonArray)?.mapNotNull { wbObj(it) } ?: emptyList()
private fun wbStrList(el: kotlinx.serialization.json.JsonElement?, key: String): List<String> =
    (wbObj(el)?.get(key) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
private fun wbStrMap(el: kotlinx.serialization.json.JsonElement?, key: String): Map<String, String> =
    wbObj(wbObj(el)?.get(key))?.entries?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.let { k to it } }?.toMap() ?: emptyMap()
private fun wbNumMap(el: kotlinx.serialization.json.JsonElement?, key: String): Map<String, Long> =
    wbObj(wbObj(el)?.get(key))?.entries?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.toDoubleOrNull()?.let { k to it.toLong() } }?.toMap() ?: emptyMap()

private fun fmtMult(m: Double): String {
    if (m == 0.0) return "0.00x"
    val t = "%.2f".format(m).trimEnd('0').trimEnd('.')
    return t + "x"
}

/** Brand glyph drawn locally per model vendor (no external assets). */
@Composable
private fun BrandIcon(id: String, name: String) {
    val c = Dsh.colors
    val key = (id + " " + name).lowercase()
    val fg = c.labelPrimary
    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(24.dp)) {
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

private fun parseColor(hex: String?): Color? {
    if (hex.isNullOrBlank()) return null
    return runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrNull()
}

private val EFFORT_LABELS = mapOf(
    "off" to "关闭", "minimal" to "极低", "low" to "低", "medium" to "中",
    "high" to "高", "xhigh" to "极高", "max" to "最高", "auto" to "自动",
)

/**
 * WorkBuddy model roster, native: brand icon + name + promo badge + credit
 * multiplier (the layout Evan asked for), per-model thinking tier and context
 * budget, and a manage mode to tick which models are shown. Visibility and
 * tiers persist through the plugin's own settings (enabledModelIds /
 * defaultThinkingEfforts / contextBudgets via its __save endpoint), so the
 * web card and the runtime catalog agree with this page.
 */
@Composable
fun WorkBuddyModelsCard(
    vm: SettingsViewModel,
    doc: JsonObject?,
    region: String,
    providerId: String,
    onRefreshCatalog: () -> Unit,
    onSaved: () -> Unit,
) {
    val c = Dsh.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val models = wbArr(doc, "models")
    val enabledIds = wbStrList(doc, "enabledModelIds")
    val savedEfforts = wbStrMap(doc, "defaultThinkingEfforts")
    val savedBudgets = wbNumMap(doc, "contextBudgets")
    var manage by rememberSaveable(region) { mutableStateOf(false) }
    var expanded by rememberSaveable(region) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    // Local drafts, seeded from the plugin document; saved on every change.
    var shownDraft by remember(doc) { mutableStateOf<Set<String>?>(null) }
    val shown: Set<String> = shownDraft ?: if (enabledIds.isEmpty()) models.mapNotNull { wbStr(it, "id") }.toSet() else enabledIds.toSet()
    var effortDraft by remember(doc) { mutableStateOf<Map<String, String>?>(null) }
    val efforts: Map<String, String> = effortDraft ?: savedEfforts
    var budgetDraft by remember(doc) { mutableStateOf<Map<String, Long>?>(null) }
    val budgets: Map<String, Long> = budgetDraft ?: savedBudgets

    fun save(shownSet: Set<String>? = null, effortMap: Map<String, String>? = null, budgetMap: Map<String, Long>? = null) {
        saving = true; saveError = null
        scope.launch {
            val value = buildJsonObject {
                if (shownSet != null) put("enabledModelIds", JsonArray(shownSet.sorted().map { JsonPrimitive(it) }))
                if (effortMap != null) put("defaultThinkingEfforts", buildJsonObject { effortMap.forEach { (k, v) -> put(k, v) } })
                if (budgetMap != null) put("contextBudgets", buildJsonObject { budgetMap.forEach { (k, v) -> put(k, v) } })
            }
            val answer = runCatching { vm.workbuddySave(region, value) }.getOrNull()
            val err = wbStr(answer, "error") ?: if (wbStr(answer, "ok") == "true") null else "save failed"
            saving = false
            if (err != null) saveError = context.getString(R.string.wb_save_error, err) else onSaved()
        }
    }

    SettingsGroupTitle(stringResource(R.string.wb_models))
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.wb_models_desc), Modifier.weight(1f), style = DshType.xs13, color = c.labelTertiary)
        DButton(stringResource(if (manage) R.string.wb_manage_done else R.string.wb_manage), { manage = !manage },
            variant = BtnVariant.Outline, size = BtnSize.Sm)
    }
    if (manage) Text(stringResource(R.string.wb_manage_desc), Modifier.padding(start = 4.dp, bottom = 8.dp), style = DshType.xs13, color = c.labelTertiary)
    saveError?.let { Text(it, Modifier.padding(start = 4.dp, bottom = 8.dp), style = DshType.xs13, color = c.error) }
    SettingsCard {
        if (models.isEmpty()) SettingsRow(stringResource(R.string.wb_models_empty), divider = false)
        val visible = if (manage) models else models.filter { wbStr(it, "id") in shown }
        if (models.isNotEmpty() && visible.isEmpty()) SettingsRow(stringResource(R.string.wb_models_none_shown), divider = false)
        visible.forEachIndexed { i, m ->
            val id = wbStr(m, "id") ?: return@forEachIndexed
            val name = wbStr(m, "name")?.takeIf { it.isNotEmpty() } ?: id
            val mult = wbNum(m, "creditMultiplier")
            val badge = wbObj(m["badge"])
            val badgeLabel = wbStr(badge, "label")
            val badgeColor = parseColor(wbStr(badge, "color"))
            val selected = settings.choice.provider?.id == providerId && settings.choice.model == id
            val isShown = id in shown
            if (i > 0) Box(Modifier.fillMaxWidth().height(0.5.dp).padding(start = 56.dp).background(c.borderL3))
            Row(
                Modifier.fillMaxWidth().clip(Radius.sm)
                    .clickable { if (manage) { val next = if (isShown) shown - id else shown + id; shownDraft = next; save(shownSet = next) } else vm.setModel(providerId, id) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BrandIcon(id, name)
                Spacer(Modifier.width(12.dp))
                Text(name, style = DshType.base16m, color = if (manage && !isShown) c.labelTertiary else c.labelPrimary, maxLines = 1)
                if (badgeLabel != null) {
                    Spacer(Modifier.width(8.dp))
                    val bg = (badgeColor ?: c.error).copy(alpha = 0.12f)
                    val fg = badgeColor ?: c.error
                    Text(badgeLabel, Modifier.clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal = 6.dp, vertical = 2.dp),
                        style = DshType.xxxs11m, color = fg, maxLines = 1)
                }
                if (mult != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(fmtMult(mult), style = DshType.s14, color = c.labelTertiary, maxLines = 1)
                }
                Spacer(Modifier.weight(1f))
                if (manage) DCheckbox(isShown, { val next = if (it) shown + id else shown - id; shownDraft = next; save(shownSet = next) })
                else {
                    if (selected) DIcon(R.drawable.dsw_check_outline, size = 20.dp, tint = c.success)
                    IconBtn(R.drawable.dsw_edit_outline, { expanded = if (expanded == id) null else id }, size = 36.dp, iconSize = 15.dp,
                        tint = if (id in efforts || id in budgets) c.link else c.labelTertiary,
                        contentDescription = stringResource(R.string.wb_model_settings))
                }
            }
            if (!manage && expanded == id) {
                val reasoning = wbObj(m["reasoning"])
                val supported = wbStrList(reasoning, "supportedEfforts")
                val canOff = wbStr(reasoning, "canDisableThinking") == "true" || id in wbStrList(doc, "offModelIds")
                val tiers = (if (canOff && "off" !in supported) listOf("off") else emptyList()) + supported
                val currentEffort = efforts[id]
                val ctx = wbNum(m, "contextWindow")?.toLong()
                val nativeCtx = wbNum(m, "nativeContextWindow")?.toLong()
                val maxTok = wbNum(m, "maxTokens")?.toLong()
                Column(Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(id, style = DshType.mono11, color = c.labelTertiary)
                    if (tiers.isNotEmpty()) {
                        Text(stringResource(R.string.wb_effort), style = DshType.xxs12, color = c.labelSecondary)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterPill(stringResource(R.string.wb_effort_default, wbStr(reasoning, "defaultEffort")?.let { EFFORT_LABELS[it] ?: it } ?: ""), currentEffort == null) {
                                val next = efforts - id; effortDraft = next; save(effortMap = next)
                            }
                            tiers.forEach { t ->
                                FilterPill(EFFORT_LABELS[t] ?: t, currentEffort == t) {
                                    val next = efforts + (id to t); effortDraft = next; save(effortMap = next)
                                }
                            }
                        }
                    } else Text(stringResource(R.string.wb_effort_none), style = DshType.xxs12, color = c.labelTertiary)
                    val meta = listOfNotNull(
                        ctx?.let { stringResource(R.string.wb_context, Fmt.tokens(it)) },
                        maxTok?.let { stringResource(R.string.wb_max_output, Fmt.tokens(it)) },
                        if (wbStr(m, "supportsImages") == "true") stringResource(R.string.wb_images) else null,
                    ).joinToString(" · ")
                    if (meta.isNotEmpty()) Text(meta, style = DshType.xxs12, color = c.labelTertiary)
                    var budgetText by remember(id, budgets[id]) { mutableStateOf(budgets[id]?.toString().orEmpty()) }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.wb_context_budget), style = DshType.xxs12, color = c.labelSecondary)
                            DInput(budgetText, { budgetText = it.filter { ch -> ch.isDigit() } },
                                placeholder = (nativeCtx ?: ctx)?.toString() ?: "", keyboardType = KeyboardType.Number)
                        }
                        DButton(stringResource(R.string.wb_apply), {
                            val v = budgetText.toLongOrNull()
                            val next = if (v == null || v <= 0) budgets - id else budgets + (id to v)
                            budgetDraft = next; save(budgetMap = next)
                        }, variant = BtnVariant.Outline, size = BtnSize.Sm, enabled = !saving)
                    }
                    Text(stringResource(R.string.wb_context_budget_hint), style = DshType.xxs12, color = c.labelTertiary)
                }
            }
        }
        SettingsRow(stringResource(R.string.wb_models_refresh), divider = models.isNotEmpty(), titleColor = c.link,
            onClick = onRefreshCatalog)
    }
}
