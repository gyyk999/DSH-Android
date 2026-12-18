package io.github.jackwener.dsh.feature.settings

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.provider.Settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jackwener.dsh.core.data.BusySend
import io.github.jackwener.dsh.core.data.Effort
import io.github.jackwener.dsh.core.data.SecretStore
import io.github.jackwener.dsh.core.data.ThemeMode
import io.github.jackwener.dsh.core.data.WorkDetails
import io.github.jackwener.dsh.core.model.PermissionPreset
import io.github.jackwener.dsh.core.data.Settings as DshSettings
import io.github.jackwener.dsh.core.data.SettingsRepository
import io.github.jackwener.dsh.core.data.UsageDao
import io.github.jackwener.dsh.core.data.UsageEntity
import io.github.jackwener.dsh.core.engine.EngineManager
import io.github.jackwener.dsh.core.engine.EngineState
import io.github.jackwener.dsh.core.engine.KernelManager
import io.github.jackwener.dsh.core.engine.KernelRelease
import io.github.jackwener.dsh.core.engine.KernelSlot
import io.github.jackwener.dsh.core.model.ToolGroup
import io.github.jackwener.dsh.R
import io.github.jackwener.dsh.core.diagnostics.DiagnosticsInput
import io.github.jackwener.dsh.core.diagnostics.DiagnosticsReport
import io.github.jackwener.dsh.core.diagnostics.ProviderFacts
import io.github.jackwener.dsh.core.provider.HeaderRow
import io.github.jackwener.dsh.core.provider.ProviderConfig
import io.github.jackwener.dsh.core.provider.appRequestHeaders
import io.github.jackwener.dsh.core.provider.appUserAgent
import io.github.jackwener.dsh.core.provider.headerRowsOf
import io.github.jackwener.dsh.core.provider.planHeaders
import io.github.jackwener.dsh.core.provider.resolveHeaderRows
import io.github.jackwener.dsh.core.provider.VerifyFailure
import io.github.jackwener.dsh.core.provider.VerifyOutcome
import io.github.jackwener.dsh.core.provider.API_CHAT
import io.github.jackwener.dsh.core.provider.probeModel
import io.github.jackwener.dsh.core.provider.verifyCandidates
import io.github.jackwener.dsh.core.platform.ShizukuShell
import io.github.jackwener.dsh.service.FloatingBallService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject

data class DoctorCheck(val title: String, val ok: Boolean?, val detail: String, val fix: Intent? = null)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext val context: Context,
    private val repo: SettingsRepository,
    private val secrets: SecretStore,
    private val engine: EngineManager,
    /** Engine restarts go through the store, so the runs they kill end as stopped (not spinning forever). */
    private val sessions: io.github.jackwener.dsh.core.session.SessionStore,
    val shizuku: ShizukuShell,
    private val shizukuInstaller: io.github.jackwener.dsh.core.platform.ShizukuInstaller,
    val account: io.github.jackwener.dsh.core.account.AccountRepository,
    usage: UsageDao,
    private val sessionDao: io.github.jackwener.dsh.core.data.SessionDao,
    private val agentScreen: io.github.jackwener.dsh.core.capability.AgentScreen,
    val updater: io.github.jackwener.dsh.core.update.AppUpdater,
) : ViewModel() {
    val settings: StateFlow<DshSettings> = repo.settings.stateIn(viewModelScope, SharingStarted.Eagerly, DshSettings())
    val usage: StateFlow<List<UsageEntity>> = usage.observe().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val engineState: StateFlow<EngineState> = engine.state
    val doctor = MutableStateFlow<List<DoctorCheck>>(emptyList())

    /**
     * One WorkBuddy SDK call. `unknown … SDK runtime method` means the running engine never
     * registered plugin-account's methods (stale engine process, or its account service was
     * still pending when the loader settled): restart the engine once and retry, so a login
     * tap self-heals instead of surfacing the raw protocol error.
     */
    private suspend fun workbuddyRequest(method: String, params: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonElement =
        try {
            engine.control().request(method, params)
        } catch (e: Exception) {
            if (e.message?.contains("unknown DeepSeek Harness SDK runtime method") != true) throw e
            // The WorkBuddy provider route and its vault credential live in the
            // third-party plugin, independent of this bridge: model calls keep
            // working while the settings page errors. Never restart the engine
            // out from under a running conversation to heal the page.
            if (sessions.hasEngineRuns()) throw e
            sessions.restartEngine()
            engine.control().request(method, params)
        }

    /** WorkBuddy plugin QR sign-in, proxied by the engine to the plugin's loopback route. */
    suspend fun workbuddyOAuth(action: String, region: String, loginId: String? = null): kotlinx.serialization.json.JsonElement =
        workbuddyRequest("workbuddy/oauth/$action", kotlinx.serialization.json.buildJsonObject {
            put("region", kotlinx.serialization.json.JsonPrimitive(region))
            if (loginId != null) put("loginId", kotlinx.serialization.json.JsonPrimitive(loginId))
        })
    /** WorkBuddy plugin status (account/credits/check-in/models), proxied to its usage route. */
    suspend fun workbuddyStatus(region: String): kotlinx.serialization.json.JsonElement =
        workbuddyRequest("workbuddy/status", kotlinx.serialization.json.buildJsonObject {
            put("region", kotlinx.serialization.json.JsonPrimitive(region))
        })
    suspend fun workbuddyCheckin(region: String): kotlinx.serialization.json.JsonElement =
        workbuddyRequest("workbuddy/checkin", kotlinx.serialization.json.buildJsonObject {
            put("region", kotlinx.serialization.json.JsonPrimitive(region))
        })
    suspend fun workbuddyRefreshModels(region: String): kotlinx.serialization.json.JsonElement =
        workbuddyRequest("workbuddy/models/refresh", kotlinx.serialization.json.buildJsonObject {
            put("region", kotlinx.serialization.json.JsonPrimitive(region))
        })
    /** Save WorkBuddy region settings (model visibility / thinking tiers / context budgets) via the plugin's Host endpoint. */
    suspend fun workbuddySave(region: String, value: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonElement =
        workbuddyRequest("workbuddy/save", kotlinx.serialization.json.buildJsonObject {
            put("region", kotlinx.serialization.json.JsonPrimitive(region))
            put("value", value)
        })

    /**
     * Mirror the plugin's model roster into settings as a synthetic provider so the
     * composer picker and default-model card can truly switch to WorkBuddy models.
     * baseUrl stays blank: renderProfilePatch skips blank-baseUrl providers, so the
     * plugin's own provider registration is never overwritten. Models are marked
     * verified so picking one does not run the third-party connection probe.
     */
    suspend fun syncWorkBuddyProvider(
        region: String,
        models: List<String>,
        meta: Map<String, io.github.jackwener.dsh.core.provider.ModelDisplayMeta> = emptyMap(),
        limits: Map<String, io.github.jackwener.dsh.core.provider.ModelLimits> = emptyMap(),
    ) {
        val id = if (region == "global") "workbuddy-global" else "workbuddy"
        if (models.isEmpty()) { repo.deleteProvider(id); return }
        repo.saveProvider(ProviderConfig(
            id = id, preset = "workbuddy",
            name = if (region == "global") "WorkBuddy 国际版" else "WorkBuddy 国内版",
            baseUrl = "", models = models, enabled = true, verified = models,
            modelMeta = meta.filterKeys { it in models },
            limits = limits.filterKeys { it in models },
        ))
    }
    val keyStatus = MutableStateFlow<String?>(null)

    val hasKey get() = secrets.read() != null
    val hasKeyFlow = MutableStateFlow(secrets.read() != null)
    fun clearKey() = viewModelScope.launch { secrets.clear(); hasKeyFlow.value = false; sessions.restartEngine() }
    val maskedKey get() = secrets.read()?.let { it.take(5) + "…" + it.takeLast(4) }

    fun setGroup(g: ToolGroup, on: Boolean) = viewModelScope.launch { repo.setGroupEnabled(g, on) }
    suspend fun saveMode(m: io.github.jackwener.dsh.core.model.SessionMode) = repo.saveMode(m)
    suspend fun deleteMode(id: String) = repo.deleteMode(id)
    /** [provider] "" = DeepSeek. */
    fun setModel(provider: String, m: String) = viewModelScope.launch { repo.setModel(provider, m) }

    // ── third-party providers ──
    // Saving changes the engine's patch layer / key environment: the engine picks it up on its next
    // idle restart (EngineManager.profileFingerprint), so nothing running is interrupted here.
    /**
     * Saves [p]; a non-blank [key] replaces the stored key (Keystore-encrypted, never in settings).
     * [headerRows] (the editor's 额外请求头) replace [p]'s headers: secret-looking values go to
     * SecretStore like the key (planHeaders); null keeps [p.headers] as they are.
     */
    suspend fun saveProvider(p: ProviderConfig, key: String?, headerRows: List<HeaderRow>? = null) {
        val k = key?.trim().orEmpty()
        val previous = repo.current().providers.firstOrNull { it.id == p.id }
        val plan = headerRows?.let { planHeaders(p.id, it, previous) }
        withContext(Dispatchers.IO) {
            if (k.isNotEmpty()) secrets.write(p.secretName, k)
            plan?.write?.forEach { (name, value) -> secrets.write(name, value) }
            plan?.clear?.forEach { secrets.clear(it) }
        }
        repo.saveProvider(p.copy(hasKey = p.hasKey || k.isNotEmpty(), headers = plan?.headers ?: p.headers))
    }
    fun deleteProvider(p: ProviderConfig) = viewModelScope.launch {
        withContext(Dispatchers.IO) { secrets.clear(p.secretName); p.headers.filter { it.secret }.forEach { secrets.clear(p.headerSecretName(it.name)) } }
        repo.deleteProvider(p.id)
    }
    /** Headers of the app's own requests to a provider (listing, connection test): the editor's rows or [p]'s stored ones. */
    private fun requestHeaders(existing: ProviderConfig?, rows: List<HeaderRow>?, sessionHeader: String?): Map<String, String> =
        appRequestHeaders(resolveHeaderRows(rows ?: headerRowsOf(existing), existing) { secrets.read(it) }, sessionHeader, appUserAgent(io.github.jackwener.dsh.BuildConfig.VERSION_NAME))
    fun setProviderEnabled(p: ProviderConfig, on: Boolean) = viewModelScope.launch { repo.saveProvider(p.copy(enabled = on)) }
    /** `GET {baseUrl}/models` with [key] (or the stored key of [existing]); also the connection test. */
    suspend fun fetchModels(baseUrl: String, key: String?, existing: ProviderConfig?, headerRows: List<HeaderRow>? = null, sessionHeader: String? = existing?.sessionHeader): Result<io.github.jackwener.dsh.core.provider.FetchedModels<io.github.jackwener.dsh.core.provider.RemoteModel>> = withContext(Dispatchers.IO) {
        val k = key?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.takeIf { it.hasKey }?.let { secrets.read(it.secretName) }
        val headers = requestHeaders(existing, headerRows, sessionHeader)
        io.github.jackwener.dsh.core.provider.fetchModelsResolving(baseUrl, k) { u, kk -> io.github.jackwener.dsh.core.provider.fetchModels(u, kk, headers) }
    }
    private fun keyFor(existing: ProviderConfig?, typed: String?): String? =
        typed?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.takeIf { it.hasKey }?.let { secrets.read(it.secretName) }

    /** 测试: real chat requests with a tool on protocol [api], [candidates] in order (ModelVerify.kt). [onTesting] runs on an IO thread. */
    suspend fun verifyModels(baseUrl: String, key: String?, existing: ProviderConfig?, candidates: List<String>, onTesting: (String) -> Unit,
        headerRows: List<HeaderRow>? = null, sessionHeader: String? = existing?.sessionHeader, api: String = existing?.api ?: API_CHAT): VerifyOutcome =
        withContext(Dispatchers.IO) {
            val k = keyFor(existing, key)
            // A fresh session id per probe: each test call stands alone (appRequestHeaders).
            verifyCandidates(candidates, onTesting = onTesting) { probeModel(baseUrl, k, it, requestHeaders(existing, headerRows, sessionHeader), api) }
        }

    /** Saves the editor's provider and, when [main] is set (a model that passed 测试), makes that model the main model. */
    suspend fun saveEdited(p: ProviderConfig, key: String?, main: String?, headerRows: List<HeaderRow>? = null) {
        saveProvider(p, key, headerRows)
        if (main != null) repo.setModel(p.id, main)
    }

    /** A single-model test from the provider list (重新测试) or the default-model picker; null when idle. */
    data class ModelCheck(val provider: String, val model: String, val busy: Boolean, val ok: Boolean = false, val message: String? = null)
    val modelCheck = MutableStateFlow<ModelCheck?>(null)

    /**
     * Tests [model] of [p] the way the editor's 测试 does and records the result. [select]: the user picked
     * it as the main model; a verified model switches at once, an untested one only after it
     * passes (or when the provider is unreachable right now: switched, flagged as untested).
     */
    fun checkModel(p: ProviderConfig, model: String, select: Boolean) = viewModelScope.launch {
        if (modelCheck.value?.busy == true) return@launch
        if (select && model in p.verified) { modelCheck.value = null; repo.setModel(p.id, model); return@launch }
        modelCheck.value = ModelCheck(p.id, model, busy = true)
        val f = withContext(Dispatchers.IO) { probeModel(p.baseUrl, keyFor(p, null), model, requestHeaders(p, null, p.sessionHeader), p.api) }
        repo.updateProvider(p.id) { cur -> cur.copy(verified = if (f == null) (cur.verified + model).distinct() else cur.verified - model) }
        modelCheck.value = when {
            f == null -> {
                if (select) repo.setModel(p.id, model)
                ModelCheck(p.id, model, busy = false, ok = true, message = context.getString(R.string.prov_test_ok, model))
            }
            select && f is VerifyFailure.Network -> {
                repo.setModel(p.id, model)
                ModelCheck(p.id, model, busy = false, message = context.getString(R.string.model_pick_offline, model, describeFailure(context, f)))
            }
            select -> ModelCheck(p.id, model, busy = false, message = context.getString(R.string.model_pick_failed, model, describeFailure(context, f)))
            else -> ModelCheck(p.id, model, busy = false, message = describeFailure(context, f))
        }
    }

    fun setEffort(e: Effort) = viewModelScope.launch { repo.setEffort(e) }
    /** 推理强度 of a third-party model as the default for new conversations (#46/#53; [level] null = the model's default). */
    fun setReasoningChoice(provider: String, model: String, level: String?) = viewModelScope.launch { repo.setReasoningChoice(provider, model, level) }
    fun setTheme(t: ThemeMode) = viewModelScope.launch { repo.setTheme(t) }
    fun setWorkDetails(w: WorkDetails) = viewModelScope.launch { repo.setWorkDetails(w) }
    fun setBusySend(b: BusySend) = viewModelScope.launch { repo.setBusySend(b) }
    fun setDefaultPreset(p: PermissionPreset) = viewModelScope.launch { repo.setDefaultPreset(p) }
    fun setAllowExternalApps(on: Boolean) = viewModelScope.launch { repo.setAllowExternalApps(on) }
    fun setVoiceOnAssist(on: Boolean) = viewModelScope.launch { repo.setVoiceOnAssist(on) }
    fun setAutoUpdateCheck(on: Boolean) = viewModelScope.launch { repo.setAutoUpdateCheck(on) }
    fun setEngineKeepAlive(on: Boolean) = viewModelScope.launch { engine.setKeepAlive(on) }
    fun setAgentScreen(on: Boolean) { viewModelScope.launch { repo.setAgentScreen(on) } }
    /** Only the degraded (untrusted) agent screen works on this phone (#60); the setting says what that means. */
    val agentScreenDegraded: Boolean get() = agentScreen.degradedReason != null
    fun restartEngine() = viewModelScope.launch { sessions.restartEngine() }
    fun diagFlagOn(flag: String) = io.github.jackwener.dsh.core.engine.EngineDiagFlags.isOn(context, flag)
    fun setDiagFlag(flag: String, on: Boolean) { io.github.jackwener.dsh.core.engine.EngineDiagFlags.set(context, flag, on); restartEngine() }
    fun diagOfficeOff() = io.github.jackwener.dsh.core.engine.EngineDiagFlags.disableOffice(context)
    fun setDiagOffice(on: Boolean) { io.github.jackwener.dsh.core.engine.EngineDiagFlags.setDisableOffice(context, on); restartEngine() }

    /** Auto-diagnosis progress/result line; null = idle, never run. */
    val autoDiag = MutableStateFlow<String?>(null)
    val autoDiagRunning = MutableStateFlow(false)

    /**
     * One-tap diagnosis round 3 (2026-12-18: round 2's five steps all crashed;
     * boot finishes — runCli returned, heap 63MB — and dies after it, last log
     * line the DeepSeek /models listing timing out after 1 ms). Steps are
     * cumulative, each removing one more post-boot suspect; first that boots
     * stays and says why:
     * a listing deadline 1 ms -> 30000 (both DeepSeek routes; the 5000 default
     *   fix already applies to every start, this tells a slow/aborted listing
     *   apart); b + workbuddy provider not written; c + safe mode (all
     *   third-party plugins paused); d + android-account/llm-deepseek-account
     *   disabled, deepseek-official route (no key = initialize failure, shown
     *   separately from a crash). All fail: clear, roll back, export hint
     *   (full diagnostics now include the Node fatal report when one exists).
     */
    fun runAutoDiag() {
        if (autoDiagRunning.value) return
        if (sessions.hasEngineRuns()) { autoDiag.value = "有对话正在运行，等它结束再自动诊断"; return }
        autoDiagRunning.value = true
        viewModelScope.launch {
            val diag = io.github.jackwener.dsh.core.engine.EngineDiagFlags
            try {
                val slots = withContext(Dispatchers.IO) { KernelManager.listSlots(context) }
                val target = slots.filter { it.installed || it.bundled }
                    .maxWithOrNull { a, b -> KernelManager.compareVersions(
                        KernelManager.displayVersion(a.version), KernelManager.displayVersion(b.version)) }
                if (target == null) { autoDiag.value = "没有可试的内核"; return@launch }
                val ver = KernelManager.displayVersion(target.version)
                data class Step(val label: String, val apply: () -> Unit)
                val steps = listOf(
                    Step("模型目录拉取放宽（modelsTimeoutMs 1ms→30000，1214 徽标链）") {
                        diag.clearAll(context); diag.setModelsTimeoutMs(context, 30_000)
                    },
                    Step("再禁用 workbuddy provider") { diag.setDisableWorkbuddy(context, true) },
                    Step("再安全模式（暂停全部第三方插件）") {
                        io.github.jackwener.dsh.core.extensions.SafeModeRequest.request()
                    },
                    Step("再禁账号路由（android-account + deepseek-account），走 deepseek-official") {
                        diag.setDisableAccountRoute(context, true)
                    },
                )
                val outcomes = mutableListOf<String>()
                for ((i, step) in steps.withIndex()) {
                    autoDiag.value = "正在自动试第 ${i + 1}/${steps.size} 步：${step.label}（内核 $ver）…" +
                        if (outcomes.isEmpty()) "" else "\n已试：" + outcomes.joinToString("；")
                    step.apply()
                    val r = engine.tryKernel(target.id, backup = i == 0)
                    if (r.ok) {
                        autoDiag.value = "成功：第 ${i + 1} 步「${step.label}」能启动 $ver，已停在这个状态上" +
                            if (i == 0) "。模型目录超时已放宽，1214 徽标链恢复" else ""
                        return@launch
                    }
                    outcomes += "第 ${i + 1} 步" + if (r.crashed) "仍崩（${r.detail.take(80)}）" else "初始化失败、没崩（${r.detail.take(80)}）"
                }
                diag.clearAll(context)
                autoDiag.value = "四步都试完了，$ver 还是起不来，已回滚旧内核。" + outcomes.joinToString("；") +
                    "。点上方「复制诊断信息」→「分享完整诊断文件」（含 fatal report），把完整诊断文件发我"
                runCatching { engine.restartActiveKernel() }
            } catch (e: Exception) {
                diag.clearAll(context)
                autoDiag.value = "自动诊断中断：${e.message ?: e.javaClass.simpleName}，点上方「复制诊断信息」→「分享完整诊断文件」发我"
                runCatching { engine.restartActiveKernel() }
            } finally { autoDiagRunning.value = false }
        }
    }

    // ---- kernel (engine) management: slots, download, switch with rollback ----
    suspend fun kernelSlots(): Pair<List<KernelSlot>, String> = withContext(Dispatchers.IO) {
        KernelManager.listSlots(context) to KernelManager.activeSlotId(context)
    }
    suspend fun kernelReleases(): List<KernelRelease> = withContext(Dispatchers.IO) { KernelManager.fetchReleases() }
    suspend fun kernelDownload(release: KernelRelease, onProgress: (Long, Long) -> Unit): KernelSlot =
        withContext(Dispatchers.IO) { KernelManager.download(context, release, onProgress) }
    suspend fun kernelDelete(slotId: String) = withContext(Dispatchers.IO) { KernelManager.deleteSlot(context, slotId) }
    /** Switch + restart; refused while a conversation is running (it would kill the turn). */
    suspend fun kernelSwitch(slotId: String) {
        check(!sessions.hasEngineRuns()) { "a conversation is running; switch kernels when it finishes" }
        engine.switchKernel(slotId)
    }
    val engineLog: String? get() = io.github.jackwener.dsh.core.engine.EngineDiagnostics.logTail(context, 4000)
    val lastEngineExit: String? get() = ReliabilityDoctor.lastExitText(context)
    /** Bumped on resume so permission rows re-check their status. */
    val permissionTick = MutableStateFlow(0)
    fun setBall(on: Boolean) = viewModelScope.launch { repo.setFloatingBall(on); FloatingBallService.setEnabled(context, on) }
    fun setBallStatus(on: Boolean) = viewModelScope.launch { repo.setBallStatus(on) }
    fun setLimits(daily: Long, session: Long) = viewModelScope.launch { repo.setLimits(daily, session) }
    fun toggleNotificationApp(pkg: String) = viewModelScope.launch {
        val cur = settings.value.notificationBlocked
        repo.setNotificationBlocked(if (pkg in cur) cur - pkg else cur + pkg)
    }

    // ── 复制诊断信息 ──
    /** The report shown in the diagnostics sheet; null = closed. Built on request, never sent anywhere by the app. */
    val diagnostics = MutableStateFlow<String?>(null)
    fun openDiagnostics() = viewModelScope.launch { diagnostics.value = buildDiagnostics() }
    fun closeDiagnostics() { diagnostics.value = null }

    /** Collects the facts for [DiagnosticsReport]: versions, device, access states, routes (hosts only), recent run ends, engine errors. */
    suspend fun buildDiagnostics(): String {
        val st = settings.value
        val shell = shizuku.access.refresh()
        val screenWhy = runCatching { agentScreen.unavailableReason() }.getOrElse { it.message }
        return withContext(Dispatchers.IO) {
            fun granted(id: String) = runCatching { PermissionCatalog.byId(id)?.check?.invoke(context) == true }.getOrDefault(false)
            val choice = st.choice
            val roles = mutableListOf<Pair<String, String>>()
            roles += "main model" to (choice.provider?.let { p -> "${p.id} / ${choice.model}" + if (choice.model in p.verified) " (passed test)" else " (not tested)" }
                ?.let { it + ", effort ${st.reasoningEffort ?: "default"}" }
                ?: "DeepSeek / ${choice.model}, effort ${st.effort.id}")
            if (st.provider.isNotEmpty() && choice.isDeepSeek) roles += "saved selection" to "${st.provider} / ${st.model} (unavailable, DeepSeek used instead)"
            val runs = runCatching { sessionDao.recentRunEnds(DiagnosticsReport.RUNS) }.getOrDefault(emptyList())
                .mapNotNull { DiagnosticsReport.outcomeOf(it.type, it.time, it.json) }
            DiagnosticsReport.build(DiagnosticsInput(
                appVersion = io.github.jackwener.dsh.BuildConfig.VERSION_NAME,
                versionCode = io.github.jackwener.dsh.BuildConfig.VERSION_CODE.toLong(),
                buildType = io.github.jackwener.dsh.BuildConfig.BUILD_TYPE,
                engineVersion = runCatching { context.assets.open("engine-version.txt").bufferedReader().use { it.readText().trim() } }.getOrNull(),
                device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
                androidRelease = android.os.Build.VERSION.RELEASE,
                sdk = android.os.Build.VERSION.SDK_INT,
                abis = android.os.Build.SUPPORTED_ABIS.toList(),
                shizuku = shizuku.access.describe(shell),
                accessibility = granted("accessibility"),
                overlay = granted("overlay"),
                batteryExempt = granted("battery"),
                notifications = granted("notifications"),
                agentScreenUnavailable = screenWhy,
                agentScreenSetting = st.agentScreen,
                agentScreenError = agentScreen.lastCreateError,
                agentScreenDegraded = agentScreen.degradedReason,
                deepseekCredential = when { hasKey -> "api key"; account.signedIn -> "account"; else -> "none" },
                roles = roles,
                providers = st.providers.map { ProviderFacts(it.id, it.preset, it.enabled, it.baseUrl, it.models, it.verified, it.interfaceType) },
                runs = runs,
                engineState = when (val e = engine.state.value) { is EngineState.Failed -> "failed: " + e.message; else -> e.javaClass.simpleName.lowercase() },
                engineErrors = DiagnosticsReport.errorLines(io.github.jackwener.dsh.core.engine.EngineDiagnostics.logTail(context, 20_000)),
                lastEngineExit = io.github.jackwener.dsh.core.engine.EngineDiagnostics.exitRecords(context).firstOrNull()?.summary,
                generatedAt = System.currentTimeMillis(),
            )) + "\n\n== boot-stage (last lines) ==\n" + io.github.jackwener.dsh.core.engine.EngineDiagnostics.bootStageLines(context).takeLast(12).joinToString("\n").ifBlank { "(none)" } + "\n\n完整 exit/tombstone 见「导出到文件」或「分享完整诊断文件」（不截断）"
        }
    }

    /** Validates against DeepSeek's /models before saving. Returns null on success, else the error. */
    suspend fun saveKey(key: String): String? {
        keyStatus.value = "checking"
        val err = validateKey(key.trim())
        keyStatus.value = err
        if (err == null) { secrets.write(key.trim()); hasKeyFlow.value = true; sessions.restartEngine() }
        return err
    }

    /** (label, package) of user apps for the notification whitelist; null while loading. */
    val installedApps = MutableStateFlow<List<Pair<String, String>>?>(null)
    fun loadInstalledApps() = viewModelScope.launch {
        if (installedApps.value != null) return@launch
        installedApps.value = withContext(Dispatchers.IO) {
            context.packageManager.getInstalledApplications(0)
                .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || it.packageName.contains("messaging") || it.packageName.contains("mms") }
                .map { context.packageManager.getApplicationLabel(it).toString() to it.packageName }
                .sortedBy { it.first.lowercase() }
        }
    }

    fun runDoctor() = viewModelScope.launch {
        val zh = context.resources.configuration.locales[0].language == "zh"
        val checks = mutableListOf<DoctorCheck>()
        PermissionCatalog.forGroups(settings.value.enabledGroups).forEach {
            checks += DoctorCheck(it.title(zh), it.check(context), it.why(zh), it.intent(context))
        }
        val shell = shizuku.access.refresh()
        checks += DoctorCheck("Shizuku", if (shell == io.github.jackwener.dsh.core.platform.ShellState.NotInstalled) null else shell.ready,
            listOfNotNull(shellStateLabel(context, shell), shellStateHint(context, shell)).joinToString(" · "), shellFixIntent(shizuku.access, shell, shizukuInstaller.bundled))
        agentScreen.lastCreateError?.let { checks += DoctorCheck(context.getString(R.string.agent_screen_doctor), false, context.getString(R.string.agent_screen_create_failed, it)) }
            ?: agentScreen.degradedReason?.let { checks += DoctorCheck(context.getString(R.string.agent_screen_doctor), true, context.getString(R.string.agent_screen_degraded)) }
        val signedIn = account.signedIn
        val third = settings.value.choice.provider
        checks += DoctorCheck(if (zh) "模型凭据" else "Model credential", hasKey || signedIn || third != null, when {
            third != null -> third.name + " / " + settings.value.choice.model
            hasKey -> "API Key " + (maskedKey ?: "")
            signedIn -> if (zh) "DeepSeek 账号" else "DeepSeek account"
            else -> if (zh) "未登录，也未设置 API Key" else "Not signed in, no API key"
        })
        val engineDetail = when (val s = engine.state.value) {
            EngineState.Ready -> (if (zh) "运行中，启动用时 " else "Running, started in ") + "${engine.startupMillis} ms"
            is EngineState.Failed -> s.message
            else -> if (zh) "空闲（按需启动）" else "Idle (starts on demand)"
        }
        checks += DoctorCheck(if (zh) "Agent 引擎" else "Agent engine", engine.state.value !is EngineState.Failed, engineDetail)
        checks += DoctorCheck(if (zh) "存储空间" else "Storage", (context.filesDir.usableSpace > 500_000_000L),
            "${context.filesDir.usableSpace / 1_000_000} MB free")
        checks += withContext(Dispatchers.IO) { ReliabilityDoctor.checks(context, zh) }
        doctor.value = checks
    }

    private suspend fun validateKey(key: String): String? = withContext(Dispatchers.IO) {
        if (key.length < 20) return@withContext "too short"
        runCatching {
            val c = URL("https://api.deepseek.com/models").openConnection() as HttpURLConnection
            c.setRequestProperty("Authorization", "Bearer $key"); c.connectTimeout = 10_000; c.readTimeout = 10_000
            val code = c.responseCode
            c.disconnect()
            if (code == 200) null else "HTTP $code"
        }.getOrElse { it.message ?: "network error" }
    }

    /** DSH holds the assistant role (默认数字助理). */
    fun isDefaultAssistant(): Boolean = runCatching {
        context.getSystemService(android.app.role.RoleManager::class.java).isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT)
    }.getOrDefault(false)

    /** The default-apps page (where the assistant picker lives on most ROMs), then voice input, then Settings. */
    fun openAssistantSettings(from: Context) {
        listOf(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS, Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_SETTINGS).firstOrNull { action ->
            runCatching { from.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        }
    }
}
