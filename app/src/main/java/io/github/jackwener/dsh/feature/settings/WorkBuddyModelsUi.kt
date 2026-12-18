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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jackwener.dsh.R
import io.github.jackwener.dsh.core.designsystem.BtnSize
import io.github.jackwener.dsh.core.designsystem.BtnVariant
import io.github.jackwener.dsh.core.designsystem.DButton
import io.github.jackwener.dsh.core.designsystem.DCheckbox
import io.github.jackwener.dsh.core.designsystem.DIcon
import io.github.jackwener.dsh.core.designsystem.Dsh
import io.github.jackwener.dsh.core.designsystem.DshType
import io.github.jackwener.dsh.core.designsystem.FilterPill
import io.github.jackwener.dsh.core.designsystem.Fmt
import io.github.jackwener.dsh.core.designsystem.IconBtn
import io.github.jackwener.dsh.core.designsystem.ModelBadgeChip
import io.github.jackwener.dsh.core.designsystem.ModelBrandIcon
import io.github.jackwener.dsh.core.designsystem.formatMultiplier
import io.github.jackwener.dsh.core.designsystem.Radius
import io.github.jackwener.dsh.core.designsystem.SettingsCard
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
                if (shownSet != null) put("enabledModelIds", JsonArray(models.mapNotNull { wbStr(it, "id") }.filter { it in shownSet }.map { JsonPrimitive(it) }))
                if (effortMap != null) put("defaultThinkingEfforts", buildJsonObject { effortMap.forEach { (k, v) -> put(k, v) } })
                if (budgetMap != null) put("contextBudgets", buildJsonObject { budgetMap.forEach { (k, v) -> put(k, v) } })
            }
            val answer = runCatching { vm.workbuddySave(region, value) }.getOrNull()
            val err = wbStr(answer, "error") ?: if (wbStr(answer, "ok") == "true") null else "save failed"
            saving = false
            if (err != null) saveError = context.getString(R.string.wb_save_error, err) else onSaved()
        }
    }

    // Title and manage button share one row; the description text that used
    // to fill the left of the button row is gone, so no blank row remains.
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 20.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.wb_models), Modifier.weight(1f), style = DshType.xs13m, color = c.labelTertiary)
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
            val badgeColor = wbStr(badge, "color")
            val selected = settings.choice.provider?.id == providerId && settings.choice.model == id
            val isShown = id in shown
            if (i > 0) Box(Modifier.fillMaxWidth().height(0.5.dp).padding(start = 50.dp).background(c.borderL3))
            Row(
                Modifier.fillMaxWidth().clip(Radius.sm)
                    .clickable { if (manage) { val next = if (isShown) shown - id else shown + id; shownDraft = next; save(shownSet = next) } else vm.setModel(providerId, id) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ModelBrandIcon(id, name, iconSize = 26.dp)
                Spacer(Modifier.width(10.dp))
                Text(name, Modifier.weight(1f), style = DshType.s14m.copy(lineHeight = 19.sp), color = if (manage && !isShown) c.labelTertiary else c.labelPrimary, maxLines = 1)
                if (badgeLabel != null) {
                    Spacer(Modifier.width(8.dp))
                    ModelBadgeChip(badgeLabel, badgeColor)
                }
                if (mult != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(formatMultiplier(mult), style = DshType.xs13, color = c.labelTertiary, maxLines = 1)
                }
                Spacer(Modifier.width(6.dp))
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
                    // Context budget as sparse tiers (like reasoning effort):
                    // 300K / 600K below the model's real maximum, and the maximum
                    // itself as the top tier (960K model -> 960K, 1M -> 1M).
                    // 默认 = the model's actual maximum, no budget saved.
                    val maxCtx = nativeCtx ?: ctx
                    if (maxCtx != null && maxCtx > 0) {
                        Text(stringResource(R.string.wb_context_budget), style = DshType.xxs12, color = c.labelSecondary)
                        fun tierLabel(t: Long) = Fmt.tokens(t).replace(".0K", "K").replace(".0M", "M")
                        val tiers = (listOf(300_000L, 600_000L).filter { it < maxCtx } + maxCtx).distinct().sorted()
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterPill(stringResource(R.string.wb_context_default, tierLabel(maxCtx)),
                                budgets[id] == null || budgets[id] == maxCtx) {
                                val next = budgets - id; budgetDraft = next; save(budgetMap = next)
                            }
                            tiers.filter { it != maxCtx }.forEach { t ->
                                FilterPill(tierLabel(t), budgets[id] == t) {
                                    val next = budgets + (id to t); budgetDraft = next; save(budgetMap = next)
                                }
                            }
                        }
                        Text(stringResource(R.string.wb_context_budget_hint), style = DshType.xxs12, color = c.labelTertiary)
                    }
                }
            }
        }
        SettingsRow(stringResource(R.string.wb_models_refresh), divider = models.isNotEmpty(), titleColor = c.link,
            onClick = onRefreshCatalog)
    }
}
