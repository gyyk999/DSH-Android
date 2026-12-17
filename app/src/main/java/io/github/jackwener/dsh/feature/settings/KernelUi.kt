package io.github.jackwener.dsh.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import io.github.jackwener.dsh.core.engine.KernelManager
import io.github.jackwener.dsh.core.engine.KernelRelease
import io.github.jackwener.dsh.core.engine.KernelSlot
import kotlinx.coroutines.launch

/**
 * 内核管理, one screen, no essays: current kernel + up-to-date state on top,
 * then ONE merged version list (installed slots and downloadable releases,
 * newest first). Each row: version, size/state, one action
 * （下载 / 切换 / 删除）. Old kernels stay until deleted by hand.
 */
@Composable
fun KernelSection(vm: SettingsViewModel) {
    val c = Dsh.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var slots by remember { mutableStateOf<List<KernelSlot>>(emptyList()) }
    var activeId by remember { mutableStateOf("") }
    var releases by remember { mutableStateOf<List<KernelRelease>?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    fun friendly(e: Throwable): String {
        val raw = e.message ?: e.javaClass.simpleName
        return if (raw.contains("channel closed")) context.getString(R.string.kernel_engine_failed) else raw
    }
    suspend fun reload() {
        val (list, active) = vm.kernelSlots()
        slots = list; activeId = active
    }
    suspend fun check(manual: Boolean) {
        runCatching { vm.kernelReleases() }
            .onSuccess { releases = it }
            .onFailure { if (manual) message = context.getString(R.string.kernel_check_failed) }
    }
    LaunchedEffect(Unit) {
        runCatching { reload() }
        check(manual = false)
    }

    fun run(label: String, block: suspend () -> String) {
        if (busy != null) return
        busy = label; message = null
        scope.launch {
            message = runCatching { block() }.getOrElse { friendly(it) }
            runCatching { reload() }
            busy = null
        }
    }

    val active = slots.firstOrNull { it.id == activeId }
    val latest = releases?.firstOrNull()
    val upToDate = latest != null && active != null &&
        KernelManager.compareVersions(KernelManager.displayVersion(latest.version), active.version) <= 0

    Spacer(Modifier.height(8.dp))
    SettingsCard {
        SettingsRow(
            stringResource(R.string.kernel_current),
            active?.let { KernelManager.displayVersion(it.version) + if (it.bundled) " · " + stringResource(R.string.kernel_bundled) else "" },
            divider = false,
            trailing = {
                when {
                    busy != null -> Tag(busy!!, Tone.Info)
                    upToDate -> Tag(stringResource(R.string.kernel_up_to_date), Tone.Success)
                    latest != null -> Tag(stringResource(R.string.kernel_latest, KernelManager.displayVersion(latest.version)), Tone.Info)
                }
            },
        )
        SettingsRow(stringResource(R.string.kernel_desc_short), null, stacked = true) {
            DButton(stringResource(R.string.kernel_check), {
                run(context.getString(R.string.kernel_checking)) {
                    check(manual = true)
                    if (releases.isNullOrEmpty()) context.getString(R.string.kernel_no_releases)
                    else if (upToDate) context.getString(R.string.kernel_up_to_date)
                    else context.getString(R.string.kernel_latest, KernelManager.displayVersion(releases!!.first().version))
                }
            }, variant = BtnVariant.Outline, size = BtnSize.Sm, enabled = busy == null)
        }
    }
    if (message != null) {
        Spacer(Modifier.height(8.dp))
        Text(message!!, Modifier.padding(horizontal = 4.dp), style = DshType.xs13, color = c.labelSecondary)
    }

    // One merged list: installed first by version, then downloadable-only.
    val installedVersions = slots.map { KernelManager.displayVersion(it.version) }.toSet()
    val downloadable = releases.orEmpty().filter { KernelManager.displayVersion(it.version) !in installedVersions }
    SettingsGroupTitle(stringResource(R.string.kernel_versions))
    SettingsCard {
        val sortedSlots = slots.sortedWith { a, b -> KernelManager.compareVersions(b.version, a.version) }
        sortedSlots.forEachIndexed { i, slot ->
            val isActive = slot.id == activeId
            SettingsRow(
                KernelManager.displayVersion(slot.version),
                listOfNotNull(
                    if (slot.bundled) stringResource(R.string.kernel_bundled) else stringResource(R.string.kernel_installed_tag),
                    if (slot.sizeBytes > 0) android.text.format.Formatter.formatShortFileSize(context, slot.sizeBytes) else null,
                    if (!slot.compatible) stringResource(R.string.kernel_incompatible) else null,
                ).joinToString(" · "),
                divider = i > 0,
                trailing = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (isActive) Tag(stringResource(R.string.kernel_active), Tone.Success)
                        else {
                            DButton(stringResource(R.string.kernel_switch), {
                                run(context.getString(R.string.kernel_switching)) {
                                    vm.kernelSwitch(slot.id)
                                    context.getString(R.string.kernel_switched, KernelManager.displayVersion(slot.version))
                                }
                            }, size = BtnSize.Sm, enabled = busy == null && slot.compatible)
                            if (!slot.bundled) DButton(stringResource(R.string.delete), {
                                run(context.getString(R.string.kernel_deleting)) {
                                    vm.kernelDelete(slot.id)
                                    context.getString(R.string.kernel_deleted, KernelManager.displayVersion(slot.version))
                                }
                            }, variant = BtnVariant.Danger, size = BtnSize.Sm, enabled = busy == null)
                        }
                    }
                },
            )
        }
        downloadable.forEachIndexed { i, release ->
            SettingsRow(
                KernelManager.displayVersion(release.version),
                android.text.format.Formatter.formatShortFileSize(context, release.sizeBytes),
                divider = sortedSlots.isNotEmpty() || i > 0,
                trailing = {
                    DButton(stringResource(R.string.kernel_download), {
                        run(context.getString(R.string.kernel_downloading)) {
                            val slot = vm.kernelDownload(release) { done, total ->
                                if (total > 0) busy = context.getString(
                                    R.string.kernel_downloading_pct, (done * 100 / total).toInt())
                            }
                            context.getString(R.string.kernel_downloaded, KernelManager.displayVersion(slot.version))
                        }
                    }, size = BtnSize.Sm, enabled = busy == null)
                },
            )
        }
    }
    Spacer(Modifier.height(12.dp))
    Text(stringResource(R.string.kernel_note_short), Modifier.padding(horizontal = 4.dp),
        style = DshType.xs13, color = c.labelTertiary)
}
