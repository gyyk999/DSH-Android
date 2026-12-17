package io.github.jackwener.dsh.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.jackwener.dsh.R
import io.github.jackwener.dsh.core.designsystem.BtnSize
import io.github.jackwener.dsh.core.designsystem.BtnVariant
import io.github.jackwener.dsh.core.designsystem.DButton
import io.github.jackwener.dsh.core.designsystem.Dsh
import io.github.jackwener.dsh.core.designsystem.DshType
import io.github.jackwener.dsh.core.designsystem.SettingsCard
import io.github.jackwener.dsh.core.designsystem.SettingsGroupTitle
import io.github.jackwener.dsh.core.designsystem.SettingsRow
import io.github.jackwener.dsh.core.designsystem.Tag
import io.github.jackwener.dsh.core.designsystem.Tone
import io.github.jackwener.dsh.core.engine.KernelRelease
import io.github.jackwener.dsh.core.engine.KernelSlot
import kotlinx.coroutines.launch

/**
 * 内核管理: current engine version, downloaded slots (kept until deleted by hand),
 * download from GitHub Releases, switch with backup + auto-rollback, delete
 * non-active slots. Switching restarts the engine; a kernel that fails to
 * boot rolls back to the previous one automatically.
 */
@Composable
fun KernelSection(vm: SettingsViewModel) {
    val c = Dsh.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var slots by remember { mutableStateOf<List<KernelSlot>>(emptyList()) }
    var activeId by remember { mutableStateOf("") }
    var releases by remember { mutableStateOf<List<KernelRelease>>(emptyList()) }
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    suspend fun reload() {
        val (list, active) = vm.kernelSlots()
        slots = list; activeId = active
    }
    LaunchedEffect(Unit) { runCatching { reload() } }

    fun run(label: String, block: suspend () -> String) {
        if (busy != null) return
        busy = label; message = null
        scope.launch {
            message = runCatching { block() }.getOrElse { it.message ?: it.javaClass.simpleName }
            runCatching { reload() }
            busy = null
        }
    }

    val active = slots.firstOrNull { it.id == activeId }
    Spacer(Modifier.height(8.dp))
    SettingsCard {
        SettingsRow(
            stringResource(R.string.kernel_current),
            active?.let { it.version + if (it.bundled) " · " + stringResource(R.string.kernel_bundled) else "" },
            divider = false,
            trailing = { if (busy != null) Tag(busy!!, Tone.Info) },
        )
        SettingsRow(stringResource(R.string.kernel_desc), null, stacked = true) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DButton(stringResource(R.string.kernel_check), {
                    run(context.getString(R.string.kernel_checking)) {
                        releases = vm.kernelReleases()
                        when {
                            releases.isEmpty() -> context.getString(R.string.kernel_no_releases)
                            releases.first().version == active?.version -> context.getString(R.string.kernel_up_to_date)
                            else -> context.getString(R.string.kernel_latest, releases.first().version)
                        }
                    }
                }, variant = BtnVariant.Outline, size = BtnSize.Sm, enabled = busy == null)
                val latest = releases.firstOrNull()
                if (latest != null && latest.version != active?.version && slots.none { it.version == latest.version }) {
                    DButton(stringResource(R.string.kernel_download_latest, latest.version), {
                        run(context.getString(R.string.kernel_downloading)) {
                            var pct = 0
                            val slot = vm.kernelDownload(latest) { done, total ->
                                if (total > 0) pct = (done * 100 / total).toInt()
                                busy = context.getString(R.string.kernel_downloading_pct, pct)
                            }
                            context.getString(R.string.kernel_downloaded, slot.version)
                        }
                    }, size = BtnSize.Sm, enabled = busy == null)
                }
            }
        }
    }
    if (message != null) {
        Spacer(Modifier.height(8.dp))
        Text(message!!, style = DshType.xs13, color = c.labelSecondary)
    }

    SettingsGroupTitle(stringResource(R.string.kernel_installed))
    SettingsCard {
        slots.forEachIndexed { i, slot ->
            val isActive = slot.id == activeId
            SettingsRow(
                slot.version,
                listOfNotNull(
                    if (slot.bundled) stringResource(R.string.kernel_bundled) else null,
                    if (slot.sizeBytes > 0) android.text.format.Formatter.formatShortFileSize(context, slot.sizeBytes) else null,
                    if (!slot.compatible) stringResource(R.string.kernel_incompatible) else null,
                ).joinToString(" · ").ifEmpty { null },
                divider = i > 0,
                stacked = true,
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isActive) {
                        Tag(stringResource(R.string.kernel_active), Tone.Success)
                    } else {
                        DButton(stringResource(R.string.kernel_switch), {
                            run(context.getString(R.string.kernel_switching)) {
                                vm.kernelSwitch(slot.id)
                                context.getString(R.string.kernel_switched, slot.version)
                            }
                        }, size = BtnSize.Sm, enabled = busy == null && slot.compatible)
                        if (!slot.bundled) DButton(stringResource(R.string.delete), {
                            run(context.getString(R.string.kernel_deleting)) {
                                vm.kernelDelete(slot.id)
                                context.getString(R.string.kernel_deleted, slot.version)
                            }
                        }, variant = BtnVariant.Danger, size = BtnSize.Sm, enabled = busy == null)
                    }
                }
            }
        }
    }

    if (releases.isNotEmpty()) {
        SettingsGroupTitle(stringResource(R.string.kernel_available))
        SettingsCard {
            releases.forEachIndexed { i, release ->
                val installed = slots.any { it.version == release.version }
                SettingsRow(
                    release.version,
                    android.text.format.Formatter.formatShortFileSize(context, release.sizeBytes),
                    divider = i > 0,
                    trailing = {
                        if (installed) Tag(stringResource(R.string.kernel_installed_tag), Tone.Neutral)
                        else DButton(stringResource(R.string.kernel_download), {
                            run(context.getString(R.string.kernel_downloading)) {
                                var pct = 0
                                val slot = vm.kernelDownload(release) { done, total ->
                                    if (total > 0) pct = (done * 100 / total).toInt()
                                    busy = context.getString(R.string.kernel_downloading_pct, pct)
                                }
                                context.getString(R.string.kernel_downloaded, slot.version)
                            }
                        }, size = BtnSize.Sm, enabled = busy == null)
                    },
                )
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    Text(stringResource(R.string.kernel_note), style = DshType.xs13, color = c.labelTertiary)
}
