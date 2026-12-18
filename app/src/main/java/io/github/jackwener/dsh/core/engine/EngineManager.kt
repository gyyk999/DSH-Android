package io.github.jackwener.dsh.core.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jackwener.dsh.core.account.AccountRepository
import io.github.jackwener.dsh.core.capability.CapabilityHub
import io.github.jackwener.dsh.core.data.SecretStore
import io.github.jackwener.dsh.core.data.SettingsRepository
import io.github.jackwener.dsh.core.provider.ReasoningLevels
import io.github.jackwener.dsh.core.provider.renderProfilePatch
import io.github.jackwener.dsh.core.session.SessionModel
import io.github.jackwener.dsh.core.session.SessionModels
import io.github.jackwener.dsh.core.session.SessionStore
import io.github.jackwener.dsh.core.session.a
import io.github.jackwener.dsh.core.session.b
import io.github.jackwener.dsh.core.session.i
import io.github.jackwener.dsh.core.session.o
import io.github.jackwener.dsh.core.session.s
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

sealed interface EngineState {
    data object Stopped : EngineState
    data object Starting : EngineState
    data object Ready : EngineState
    data class Failed(val message: String) : EngineState
}

/** Neither a DeepSeek API key nor a DeepSeek account login: the engine is up, but no model route can authenticate. */
class NoCredentialsException : Exception("No DeepSeek API key and not signed in to a DeepSeek account")
class EngineStartException(message: String, val log: String?, cause: Throwable) : Exception(message, cause)
/** Android refused to start the engine's foreground service from the background (Android 12+). */
class EngineBackgroundStartException(cause: Throwable) : Exception("foreground service start not allowed from the background", cause)

/**
 * A model route: provider + model + effort ([effort] is the Effort id for DeepSeek, a level the engine
 * reported for a third-party model (#46), or "" to send none: the model's own default). The process-wide
 * one (`initialize`) is the default; each conversation sends its own (`android/session/model`, #53).
 */
data class EngineRoute(val provider: String, val model: String, val effort: String) {
    val isDeepSeek: Boolean get() = provider.startsWith("deepseek-")
}

/** The selected third-party route could not be initialized (engine fell back to DeepSeek). */
class RouteUnavailableException(message: String) : Exception(message)

/**
 * Owns the `:engine` process from the app side: starts it on demand, wires the SDK and capability
 * channels, and shuts it down after idling. See docs/ENGINE-CONTRACT.md.
 *
 * Credentials: an API key (passed as `DEEPSEEK_API_KEY` at process start) or a DeepSeek account
 * login (held by the engine itself). Precedence mirrors dsh's `initializeDefaultModel`: the account
 * route `deepseek-account` is used only when no API key is configured; otherwise
 * `deepseek-official`. The engine starts without either, because account login runs inside it.
 *
 * Third-party providers (Settings → 模型服务): the app writes its settings layer
 * `$DSH_HOME/android/app-layer.patch.yml` (a launcher overlay; llm-service-lite providers, see
 * core/provider/Providers.kt) before each start and passes each provider key as
 * `DSH_ANDROID_KEY_<ID>`. Both are read once at process start, so a change to either (the
 * [profileFingerprint]) restarts the engine when it is idle, like a route change.
 */
@Singleton
class EngineManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    private val secrets: SecretStore,
    private val capabilities: Lazy<CapabilityHub>,
    private val sessions: Lazy<SessionStore>,
    private val account: Lazy<AccountRepository>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.e(TAG, "engine task crashed", e) })
    private val mutex = Mutex()
    private val _state = MutableStateFlow<EngineState>(EngineState.Stopped)
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private var sdk: JsonRpcPeer? = null
    private var bridge: JsonRpcPeer? = null
    private var connection: ServiceConnection? = null
    private var idleJob: Job? = null
    var startupMillis: Long = 0; private set

    /** Incremented on every engine start; sessions must be resumed once per generation. */
    @Volatile var generation: Int = 0; private set
    /**
     * Highest generation that has been torn down (stopped, crashed or failed to start). Anything a
     * retired generation still delivers describes a process that no longer exists.
     */
    @Volatile var retiredGeneration: Int = 0; private set
    private val _route = MutableStateFlow<EngineRoute?>(null)
    /** Route of the running engine (null while stopped). A settings change that differs waits until no run is active. */
    val route: StateFlow<EngineRoute?> = _route.asStateFlow()
    private var activeRoute: EngineRoute?
        get() = _route.value
        set(v) { _route.value = v }
    /** Device time zone the running engine was started with (TZ is read once, at process start). */
    @Volatile private var startedTz: String = TimeZone.getDefault().id
    /** DSH_ANDROID_LOCALE the running process got (approval texts, account pages, extension labels follow the app language). */
    @Volatile private var startedLocale: String = Locale.getDefault().toLanguageTag()
    /** Whether an SDK session was opened in this generation (then a route change needs a restart). */
    @Volatile private var sessionsOpened = false
    private var death: CompletableDeferred<Unit>? = null
    /** Generation we asked to exit; its channel closing is not a crash. */
    @Volatile private var expectedExit = -1
    /** Backoff + circuit breaker for unexpected engine exits (see RestartPolicy). */
    val restarts = RestartPolicy()

    /** The DeepSeek route: the account only without an API key (dsh's `initializeDefaultModel` precedence). */
    private fun deepSeekRoute(hasKey: Boolean) =
        if (!hasKey && account.get().signedIn && !EngineDiagFlags.disableLlmAccountRoute(context)) "deepseek-account" else "deepseek-official"

    /** The default model's route (`initialize`; conversations send their own, [sessionRoute]). */
    private fun wantedRoute(st: io.github.jackwener.dsh.core.data.Settings, hasKey: Boolean): EngineRoute =
        SessionModels.route(SessionModels.default(st), st, engineReasoning ?: st.reasoningCatalog, deepSeekRoute(hasKey))

    /** The engine route of one conversation's model (#53; an available one, see SessionModels.resolve). */
    suspend fun sessionRoute(m: SessionModel): EngineRoute {
        val st = settings.current()
        return SessionModels.route(m, st, engineReasoning ?: st.reasoningCatalog, deepSeekRoute(secrets.read() != null))
    }

    /** web_search needs a DeepSeek credential: the API key, or the account while on the account route. */
    private fun webSearch(st: io.github.jackwener.dsh.core.data.Settings, hasKey: Boolean) = hasKey || st.choice.isDeepSeek

    private fun profilePatch(st: io.github.jackwener.dsh.core.data.Settings, hasKey: Boolean): String {
        // Round 3 step b: workbuddy provider not written at all.
        val providers = if (EngineDiagFlags.disableWorkbuddy(context)) st.providers.filter { it.id != "workbuddy" } else st.providers
        val defaultModel = SessionModels.route(SessionModels.default(st), st, st.reasoningCatalog, deepSeekRoute(hasKey))
            .let { if (it.provider == "workbuddy" && EngineDiagFlags.disableWorkbuddy(context))
                EngineRoute(deepSeekRoute(hasKey), io.github.jackwener.dsh.core.provider.DEFAULT_DEEPSEEK_MODEL, st.effort.id) else it }
        // Default fix (round 3): stale kernel slots / device profile still carry
        // modelsTimeoutMs: 1 (the pre-0.3 cold-start shrink); in 0.3 that is the
        // /models listing request's own deadline, so every fetch aborted at 1 ms
        // and the snapshot badge (1214) never arrived. The app layer is the top
        // overlay, so pinning the upstream default (5000) here reaches every
        // slot. Diagnosis step a raises it to 30000 to tell a slow listing /
        // abort path apart from the post-boot crash. Row ids verified in the
        // staged 0.3 tree (dsh-base cordis.patch.yml); both rows also exist in
        // 0.2.1-rc.5 (rollback kernel), where 5000 is likewise the default.
        val listingMs = EngineDiagFlags.modelsTimeoutMs(context).takeIf { it > 0 } ?: 5000
        val diagRows = buildString {
            append("- id: llm-deepseek\n  config: {\"modelsTimeoutMs\":$listingMs}\n")
            // Step d disables this row below; never emit both entries for one id.
            if (!EngineDiagFlags.disableLlmAccountRoute(context))
                append("- id: llm-deepseek-account\n  config: {\"modelsTimeoutMs\":$listingMs}\n")
            // Round 2: prime-suspect native chain off (office-kit -> libreoffice-kit -> koffi).
            if (EngineDiagFlags.disableOffice(context))
                append("- id: office-kit\n  disabled: true\n- id: tool-document\n  disabled: true\n")
            // Round 3 step d / round 4 split: each row independently.
            if (EngineDiagFlags.disableAndroidAccount(context))
                append("- id: android-account\n  disabled: true\n")
            if (EngineDiagFlags.disableLlmAccountRoute(context))
                append("- id: llm-deepseek-account\n  disabled: true\n")
        }
        return io.github.jackwener.dsh.core.extensions.appendPatchRows(
            renderProfilePatch(providers, webSearch(st, hasKey), io.github.jackwener.dsh.core.provider.appProductToken(io.github.jackwener.dsh.BuildConfig.VERSION_NAME),
                // Plugins' own sessions take the default (the stored levels: the patch must not depend on what this process reported).
                defaultModel = defaultModel),
            io.github.jackwener.dsh.core.extensions.ExtensionsEngineInputs.patchRows(st.mcpServers, File(context.filesDir, "dsh-home").path) + diagRows)
    }

    /** Provider keys and secret header values, plus the extensions' environment (plugin registries, MCP header secrets): env var name → value. */
    private fun providerKeys(st: io.github.jackwener.dsh.core.data.Settings): Map<String, String> {
        val enabled = st.providers.filter { it.enabled }
        val keys = enabled.filter { it.hasKey }.mapNotNull { p -> secrets.read(p.secretName)?.let { p.keyEnv to it } }
        val headers = enabled.flatMap { p -> p.headers.filter { it.secret }.mapNotNull { h -> secrets.read(p.headerSecretName(h.name))?.let { p.headerEnv(h.name) to it } } }
        return (keys + headers).toMap() + mapOf("DSH_CATALOG_STAGE" to EngineDiagFlags.catalogStage(context).toString(), "DSH_ACCOUNT_INIT_STAGE" to EngineDiagFlags.accountInitStage(context).toString()) + io.github.jackwener.dsh.core.extensions.ExtensionsEngineInputs.env(st.pluginRegistry, st.pluginRegistryCustom, st.mcpServers, secrets::read)
    }

    /** What a running process has baked in at start: the patch layer and the provider keys (hashed, never stored). */
    private fun profileFingerprint(st: io.github.jackwener.dsh.core.data.Settings, hasKey: Boolean): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update(profilePatch(st, hasKey).toByteArray())
        providerKeys(st).toSortedMap().forEach { (k, v) -> md.update("$k=$v\n".toByteArray()) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
    @Volatile private var activeFingerprint: String? = null
    /** Reasoning levels the running engine reported (null until it answers); [wantedRoute] prefers them to the stored copy. */
    @Volatile private var engineReasoning: Map<String, io.github.jackwener.dsh.core.provider.ModelReasoning>? = null
    /** A third-party route that failed to initialize in this generation, and why. */
    @Volatile private var failedRoute: Pair<EngineRoute, String>? = null

    /**
     * Returns a ready SDK peer for prompts, starting the engine if needed. The route is
     * process-wide (`initialize`): a changed model / effort / credential route re-initializes an
     * engine that has not opened sessions yet, or restarts an idle one, before the next prompt.
     * While any run is active (including the caller's own, when it steers a running session) the
     * old route is kept: restarting would kill those turns.
     * Throws [NoCredentialsException] (with the engine left running, so the user can sign in)
     * when there is neither an API key nor an account login.
     */
    /** The running engine's channel, without starting one (null while stopped or starting). */
    fun sdkIfReady(): JsonRpcPeer? = sdk?.takeIf { state.value == EngineState.Ready }

    suspend fun sdk(): JsonRpcPeer = sdk(null)

    /**
     * [sdk] for a prompt of a conversation running on [route] (its own model, #53; null = the default):
     * the credential / failed-route checks apply to that route, not to the default.
     */
    suspend fun sdk(route: EngineRoute?): JsonRpcPeer = mutex.withLock {
        val st = settings.current()
        val hasKey = secrets.read() != null
        val peer = sdk?.takeIf { _state.value == EngineState.Ready }?.let { peer ->
            val want = wantedRoute(st, hasKey)
            when {
                sessions.get().hasEngineRuns() -> peer
                // The device time zone changed since start: a new process picks it up (when idle, like a route change).
                TimeZone.getDefault().id != startedTz -> { Log.i(TAG, "time zone changed: restarting engine"); shutdownLocked(); null }
                // The app language changed (设置 → 语言, or the system's per-app language): same, when idle.
                Locale.getDefault().toLanguageTag() != startedLocale -> { Log.i(TAG, "language changed: restarting engine"); shutdownLocked(); null }
                // Providers / keys / web search changed: only a new process reads them.
                profileFingerprint(st, hasKey) != activeFingerprint -> { Log.i(TAG, "model providers changed: restarting engine"); shutdownLocked(); null }
                want == activeRoute -> peer
                // This process already failed that route with the same configuration: report it (below) without churning.
                want == failedRoute?.first -> peer
                !sessionsOpened -> runCatching { initialize(peer, want); peer }.getOrElse {
                    Log.w(TAG, "re-initialize failed; restarting", it); shutdownLocked(); null
                }
                else -> { Log.i(TAG, "route changed: restarting engine"); shutdownLocked(); null }
            }
        } ?: startLocked(st, hasKey)
        val want = wantedRoute(st, hasKey)
        val deepSeek = route?.isDeepSeek ?: st.choice.isDeepSeek
        // The default route failed `initialize` (the engine runs on DeepSeek): prompts that need it say why.
        val unavailable = if (route == null) want != activeRoute && !deepSeek else route == failedRoute?.first
        if (unavailable && !sessions.get().hasEngineRuns()) {
            val target = route ?: want
            throw RouteUnavailableException("${st.providers.firstOrNull { it.id == target.provider }?.name ?: target.provider} / ${target.model}: ${failedRoute?.second ?: "unavailable"}")
        }
        if (deepSeek && !hasKey && !account.get().signedIn) throw NoCredentialsException()
        peer
    }

    /** A ready peer for control traffic (account login, profile); never restarts a running engine. */
    suspend fun control(): JsonRpcPeer = mutex.withLock {
        sdk?.takeIf { _state.value == EngineState.Ready } ?: startLocked(settings.current(), secrets.read() != null)
    }

    /** SessionStore is about to open (create/resume) an SDK session in the current generation. */
    fun markSessionOpened() { sessionsOpened = true }

    private suspend fun initialize(peer: JsonRpcPeer, route: EngineRoute) {
        withTimeout(90_000) {
            peer.request("initialize", buildJsonObject {
                put("cwd", File(context.filesDir, "home").path)
                put("provider", route.provider)
                put("model", route.model)
                if (route.effort.isNotEmpty()) put("reasoningEffort", route.effort)
                put("approvalRequests", true)
                putJsonObject("capabilities") { put("userQuestions", true) }
            })
        }
        activeRoute = route
        Log.i(TAG, "SDK route ${route.provider}/${route.model}/${route.effort}")
    }

    /**
     * Ask the engine for every third-party model's reasoning levels (`android/models/reasoning`,
     * plugin-guard; #46) and store them: the composer lists them, and [wantedRoute] sends a saved
     * level only while the model offers it. Unanswered (timeout, error) keeps the stored catalog.
     */
    private suspend fun refreshReasoning(peer: JsonRpcPeer, st: io.github.jackwener.dsh.core.data.Settings) {
        val routes = st.providers.filter { it.enabled && it.models.isNotEmpty() && it.baseUrl.isNotBlank() }.flatMap { p -> p.models.map { p to it } }
        if (routes.isEmpty()) return
        val result = runCatching {
            withTimeout(30_000) {
                peer.request("android/models/reasoning", buildJsonObject {
                    putJsonArray("models") { routes.forEach { (p, m) -> addJsonObject { put("provider", p.id); put("model", m) } } }
                })
            }
        }.onFailure { Log.w(TAG, "android/models/reasoning unavailable", it) }.getOrNull() ?: return
        val catalog = ReasoningLevels.parse(result) { provider, model -> st.providers.firstOrNull { it.id == provider }?.limits?.get(model)?.reasoning }
        engineReasoning = catalog
        runCatching { settings.setReasoningCatalog(catalog) }.onFailure { Log.w(TAG, "could not store reasoning levels", it) }
    }

    private suspend fun startLocked(st: io.github.jackwener.dsh.core.data.Settings, hasKey: Boolean): JsonRpcPeer {
        _state.value = EngineState.Starting
        val t0 = System.currentTimeMillis()
        val gen = generation + 1
        try {
            var service = bind(gen, st.engineKeepAlive)
            if (runCatching { service.isRunning() }.getOrDefault(false)) {
                // A previous :main died while :engine survived; Node runs once per process, so replace it.
                Log.w(TAG, "engine process already ran Node; replacing it")
                val dying = death
                connection?.let { runCatching { context.unbindService(it) } }
                connection = null
                killEngineProcess()
                withTimeoutOrNull(5_000) { dying?.await() }
                service = bind(gen, st.engineKeepAlive)
            }
            val tBound = System.currentTimeMillis()
            val fingerprint = profileFingerprint(st, hasKey)
            withContext(Dispatchers.IO) { writeProfilePatch(profilePatch(st, hasKey)) }
            val handles = withContext(Dispatchers.IO) { service.start(environment(secrets.read(), providerKeys(st))) }
            val sdkIn = ParcelFileDescriptor.AutoCloseOutputStream(handles.pfd("sdk_in"))
            val sdkOut = ParcelFileDescriptor.AutoCloseInputStream(handles.pfd("sdk_out"))
            val bridgeFd = handles.pfd("bridge")
            val peer = JsonRpcPeer("sdk", sdkOut, sdkIn, scope,
                onRequest = { m, p -> sessions.get().onServerRequest(m, p) },
                onNotification = { m, p -> if (m.startsWith("account.") || m.startsWith("deepseek.")) account.get().onNotification(m, p) else sessions.get().onNotification(m, p, gen) },
                onClosed = { onEngineGone(gen) })
            val bridgePeer = JsonRpcPeer("bridge",
                ParcelFileDescriptor.AutoCloseInputStream(bridgeFd),
                ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(bridgeFd.fileDescriptor)),
                scope,
                onRequest = { m, p -> capabilities.get().onBridgeRequest(m, p) },
                onNotification = { m, p -> if (m == "budget/exceeded") sessions.get().onBudgetExceeded(p) else capabilities.get().onBridgeNotification(m, p) },
                onClosed = {})
            peer.start(); bridgePeer.start()
            sessionsOpened = false
            // The account decides the route when there is no key; read it before `initialize`.
            runCatching { withTimeout(90_000) { peer.request("account/state") } }
                .onSuccess { account.get().onEngineView(it) }
                .onFailure { Log.w(TAG, "account/state unavailable", it) }
            // Before `initialize`: the route's reasoning level must be one this engine accepts.
            engineReasoning = null
            refreshReasoning(peer, st)
            val tBooted = System.currentTimeMillis()
            val want = wantedRoute(st, hasKey)
            failedRoute = null
            try {
                initialize(peer, want)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException || st.choice.isDeepSeek) throw e
                // A broken third-party route must not take the engine (account login, DeepSeek) down.
                Log.w(TAG, "third-party route ${want.provider}/${want.model} failed; falling back to DeepSeek", e)
                failedRoute = want to (e.message ?: e.javaClass.simpleName)
                initialize(peer, EngineRoute(deepSeekRoute(hasKey), io.github.jackwener.dsh.core.provider.DEFAULT_DEEPSEEK_MODEL, st.effort.id))
            }
            activeFingerprint = fingerprint
            sdk = peer; bridge = bridgePeer
            generation = gen
            capabilities.get().attach(bridgePeer)
            bridgePeer.notify("budget/update", buildJsonObject {
                if (st.sessionTokenLimit > 0) put("sessionTokenLimit", st.sessionTokenLimit)
                if (st.dailyTokenLimit > 0) put("dailyTokenLimit", st.dailyTokenLimit)
            })
            startupMillis = System.currentTimeMillis() - t0
            _state.value = EngineState.Ready
            // A kernel-switch trial that reached Ready is kept (KernelManager).
            runCatching { KernelManager.confirmSwitch(context) }
            // bind = :engine process + service up (Android); boot = Node + dsh until account/state answers.
            Log.i(TAG, "engine gen $gen ready in ${startupMillis}ms (bind ${tBound - t0}, boot ${tBooted - tBound}, initialize ${System.currentTimeMillis() - tBooted})")
            scope.launch { delay(RestartPolicy.STABLE_MS); if (generation == gen && sdk === peer) restarts.recordHealthy() }
            return peer
        } catch (e: Exception) {
            Log.e(TAG, "engine start failed", e)
            if (e is EngineBackgroundStartException) { teardown(gen); throw e }
            restarts.recordFailure()
            val detail = engineLogTail()
            teardown(gen)
            killEngineProcess()
            _state.value = EngineState.Failed(listOfNotNull(e.message ?: e.javaClass.simpleName, detail).joinToString("\n"))
            throw EngineStartException(e.message ?: e.javaClass.simpleName, detail, e)
        }
    }

    private fun engineLogTail(): String? = runCatching {
        // 600 chars hid the fatal line; include the system exit reason too
        // (signal/LMK deaths write nothing to stderr, only the exit record).
        EngineDiagnostics.collectExitInfo(context)
        val exit = EngineDiagnostics.exitRecords(context).firstOrNull()
            ?.takeIf { System.currentTimeMillis() - it.time < 10 * 60_000 }?.summary
        listOfNotNull(exit?.let { "exit: $it" }, EngineDiagnostics.fatalReportSummary(context), EngineDiagnostics.logTail(context, 8000))
            .joinToString("\n").ifBlank { null }
    }.getOrNull()

    /** Called when there is no running work; stops the engine after [IDLE_MS] (never with 引擎常驻). */
    fun scheduleIdleShutdown() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_MS)
            if (!EngineKeepAlive.mayStopWhenIdle(settings.current().engineKeepAlive, sessions.get().hasRunning(), account.get().busy)) return@launch
            stop()
        }
    }

    /**
     * 引擎常驻 ([EngineKeepAlive]): starts the engine when the setting is on and it is not running
     * (app start, boot, app update, the setting turned on, after a stop or an unexpected exit).
     * Nothing while the crash-loop breaker is open; then (or with the setting off) a [restored]
     * service, one Android re-created without an engine in it, is stopped instead.
     */
    fun keepAlive(restored: Boolean = false) {
        scope.launch {
            val s = _state.value
            if (s != EngineState.Stopped && s !is EngineState.Failed) return@launch
            if (!settings.current().engineKeepAlive || restarts.open) {
                // Under the lock: a start in progress must not lose its service.
                if (restored) mutex.withLock { if (_state.value == EngineState.Stopped && connection == null) context.stopService(Intent(context, EngineService::class.java)) }
                return@launch
            }
            Log.i(TAG, "keep-alive: starting the engine")
            runCatching { control() }.onFailure { Log.w(TAG, "keep-alive start failed", it) }
        }
    }

    /** The 引擎常驻 switch: on starts the engine now; off lets it stop after the usual idle time. */
    suspend fun setKeepAlive(on: Boolean) {
        settings.setEngineKeepAlive(on)
        if (on) { idleJob?.cancel(); keepAlive() } else if (_state.value == EngineState.Ready) scheduleIdleShutdown()
    }

    fun cancelIdleShutdown() { idleJob?.cancel() }

    /**
     * Switch the active kernel slot and restart the engine on it. The switch is
     * a trial until the new engine reaches Ready; any start failure rolls the
     * pointer back and restarts the previous kernel. Data is backed up first
     * (KernelManager.beginSwitch). Throws with the previous kernel restored.
     */
    suspend fun switchKernel(slotId: String) {
        mutex.withLock {
            withContext(Dispatchers.IO) { KernelManager.beginSwitch(context, slotId) }
            shutdownLocked()
            try {
                startLocked(settings.current(), secrets.read() != null)
            } catch (e: Exception) {
                Log.w(TAG, "kernel switch to $slotId failed; rolling back", e)
                withContext(Dispatchers.IO) { KernelManager.rollbackSwitch(context) }
                runCatching { startLocked(settings.current(), secrets.read() != null) }
                    .onFailure { Log.e(TAG, "rollback kernel also failed to start", it) }
                throw e
            }
        }
    }

    /**
     * One auto-diagnosis trial: switch to [slotId] and start; true when Ready
     * (confirmSwitch runs inside startLocked). On failure the pointer rolls
     * back WITHOUT restarting the previous kernel — the next trial follows
     * immediately, so booting the old kernel between trials is wasted work
     * and would fight the diagnosis loop. Caller restarts the previous
     * kernel itself when every trial fails.
     */
    /** One auto-diagnosis trial's outcome; [crashed] separates a native signal death from an initialize failure. */
    data class TrialResult(val ok: Boolean, val crashed: Boolean, val detail: String)

    suspend fun tryKernel(slotId: String, backup: Boolean): TrialResult = mutex.withLock {
        withContext(Dispatchers.IO) { KernelManager.beginSwitch(context, slotId, backup) }
        shutdownLocked()
        val t0 = System.currentTimeMillis()
        try {
            startLocked(settings.current(), secrets.read() != null)
            TrialResult(true, false, "")
        } catch (e: Exception) {
            Log.w(TAG, "auto-diag trial $slotId failed; pointer rolled back", e)
            withContext(Dispatchers.IO) { KernelManager.rollbackSwitch(context) }
            shutdownLocked()
            // A signal death leaves a fresh SIGNALED/CRASH_NATIVE exit record;
            // an initialize failure (e.g. deepseek-official with no key, step d)
            // leaves none and must not be reported as a crash. Give the system
            // a moment to record the exit before judging.
            delay(2_000)
            EngineDiagnostics.collectExitInfo(context)
            val exit = EngineDiagnostics.exitRecords(context).firstOrNull()
                ?.takeIf { it.time >= t0 - 5_000 && (it.summary.contains("SIGNALED") || it.summary.contains("CRASH_NATIVE")) }
            TrialResult(false, exit != null, exit?.summary ?: (e.message ?: e.javaClass.simpleName))
        }
    }

    /** Outcome of one catalog-stage probe: survived, native-crash or not, and whether the account listing really ran. */
    data class CatalogProbe(val ok: Boolean, val crashed: Boolean, val detail: String, val exercised: Boolean, val badge: String?)

    /**
     * Force the catalog path once and watch it settle (four-stage validation):
     * Ready alone proves nothing, because stage 4 refreshes in the background
     * and a listing crash lands after startup. Polls deepseek/models until the
     * refresh settles, then a grace window, then re-checks the engine answers.
     * A missing method (android-account itself is the culprit) degrades to
     * Ready + grace, noted in the detail.
     */
    suspend fun probeCatalog(stage: Int): CatalogProbe {
        val peer = sdkIfReady() ?: return CatalogProbe(false, false, "引擎未就绪", false, null)
        val t0 = System.currentTimeMillis()
        var exercised = stage == 1
        var badge: String? = null
        var detail = ""
        var settled = false
        try {
            var first = true
            while (System.currentTimeMillis() - t0 < 60_000) {
                val r = withTimeout(15_000) {
                    peer.request("deepseek/models", buildJsonObject { if (first) put("force", true) })
                } as? kotlinx.serialization.json.JsonObject
                first = false
                if (r == null) { detail = "deepseek/models 无响应"; break }
                val routes = r.a("routes").orEmpty().mapNotNull { it as? kotlinx.serialization.json.JsonObject }
                val accountRoute = routes.firstOrNull { it.s("route") == "deepseek-account" }
                if (accountRoute != null && ((accountRoute.i("count") ?: 0) > 0 || accountRoute.s("error") != null)) exercised = true
                badge = r.a("models").orEmpty().mapNotNull { it as? kotlinx.serialization.json.JsonObject }
                    .firstOrNull { it.s("id") == "deepseek-flash" }?.o("badge")?.s("label") ?: badge
                detail = routes.joinToString("；") { rt ->
                    val err = rt.s("error")
                    if (err != null) "${rt.s("route")} 失败 $err" else "${rt.s("route")} ${rt.i("count") ?: 0} 个模型"
                }
                if (r.b("refreshing") != true && (stage == 1 || routes.isNotEmpty())) { settled = true; break }
                delay(1_000)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (e.message?.contains("unknown") == true && _state.value == EngineState.Ready) {
                delay(3_000)
                return CatalogProbe(_state.value == EngineState.Ready, false, "android-account 未恢复，目录探针不可用，仅验启动", false, null)
            }
            delay(2_000)
            EngineDiagnostics.collectExitInfo(context)
            val exit = EngineDiagnostics.exitRecords(context).firstOrNull()
                ?.takeIf { it.time >= t0 - 5_000 && (it.summary.contains("SIGNALED") || it.summary.contains("CRASH_NATIVE")) }
            return CatalogProbe(false, exit != null, exit?.summary ?: (e.message ?: e.javaClass.simpleName), exercised, badge)
        }
        if (!settled) return CatalogProbe(false, false, "目录探针 60s 未 settle（$detail）", exercised, badge)
        delay(3_000) // grace: a background listing crash lands here, not at Ready
        val alive = _state.value == EngineState.Ready && runCatching {
            withTimeout(10_000) { peer.request("account/state") }
        }.isSuccess
        if (!alive) {
            delay(2_000)
            EngineDiagnostics.collectExitInfo(context)
            val exit = EngineDiagnostics.exitRecords(context).firstOrNull()
                ?.takeIf { it.time >= t0 - 5_000 && (it.summary.contains("SIGNALED") || it.summary.contains("CRASH_NATIVE")) }
            return CatalogProbe(false, exit != null, exit?.summary ?: "目录探针后引擎无响应", exercised, badge)
        }
        return CatalogProbe(true, false, detail, exercised, badge)
    }

    /**
     * Round 4 formal fix (2026-12-18): round 3 proved the cumulative state
     * (listing 30s + no workbuddy + safe mode + no account route) boots
     * 0.3.0-rc.3. Restore one piece at a time, automatically, and keep only
     * what actually crashes disabled — the minimal state becomes the formal
     * default, no diagnosis tap needed. Order: listing timeout back to the
     * 5000 default fix, android-account (badge/bridge SDK surface),
     * llm-deepseek-account (account model route), safe-mode plugins,
     * workbuddy provider. A crashed restore is re-disabled and the rest
     * still get their trial; the summary names the culprit(s) and the cost
     * (account route off = 1214 badge only via an API-key official listing).
     * Runs once automatically when a previous crash / disabled state exists;
     * [force] re-runs from Settings. Returns the summary line.
     */
    suspend fun autoRestore(force: Boolean = false, onProgress: (String) -> Unit = {}): String {
        val diag = EngineDiagFlags
        // Self-heal (2026-12-18): once a minimal usable state is settled,
        // never re-run trials on launch. The v3 guard re-ran whenever signed
        // in with no validated catalog stage, crash-looping into the restart
        // breaker (9 crashes, paused). Only Settings force re-runs.
        if (!force && diag.restoreDone(context)) {
            if (restarts.open) { restarts.recordHealthy(); runCatching { restartActiveKernel() } }
            return diag.restoreSummary(context) ?: ""
        }
        val slots = withContext(Dispatchers.IO) { KernelManager.listSlots(context) }
        val target = slots.filter { it.installed || it.bundled }
            .maxWithOrNull { a, b -> KernelManager.compareVersions(KernelManager.displayVersion(a.version), KernelManager.displayVersion(b.version)) }
            ?: return "没有可试的内核"
        val ver = KernelManager.displayVersion(target.version)
        val anyDisabled = diag.disableWorkbuddy(context) || diag.disableAndroidAccount(context) || diag.disableLlmAccountRoute(context)
        if (!force && !anyDisabled && !account.get().signedIn) {
            // No crash-driven disabled state and no account listing to validate.
            diag.setRestoreDone(context, true); return ""
        }
        // Baseline = round 3's proven cumulative state.
        diag.setModelsTimeoutMs(context, 30_000)
        diag.setDisableWorkbuddy(context, true)
        diag.setDisableAccountRoute(context, true)
        io.github.jackwener.dsh.core.extensions.SafeModeRequest.request()
        onProgress("正在确认已知能启动的状态（内核 $ver）…")
        val base = tryKernel(target.id, backup = true)
        if (!base.ok) {
            diag.clearAll(context)
            runCatching { restartActiveKernel() }
            val msg = "已知状态也起不来 $ver，已回滚旧内核。点「复制诊断信息」→「分享完整诊断文件」发我"
            diag.setRestoreSummary(context, msg); onProgress(msg); return msg
        }
        data class Restore(val label: String, val cost: String, val apply: () -> Unit, val revert: () -> Unit)
        val restores = listOf(
            Restore("模型目录超时恢复 5000 默认修复", "保持 30000（1214 拉取更慢但能到）",
                { diag.setModelsTimeoutMs(context, 0) }, { diag.setModelsTimeoutMs(context, 30_000) }),
            Restore("恢复 android-account（1214 徽标链/WorkBuddy 桥）", "徽标链与 WorkBuddy 桥不可用",
                { diag.setDisableAndroidAccount(context, false) }, { diag.setDisableAndroidAccount(context, true) }),
            Restore("恢复账号模型路由 deepseek-account（目录四阶段自动验证）", "走 deepseek-official；无 API key 时 1214 徽标拉不到、账号模型不可用",
                { diag.setDisableLlmAccountRoute(context, false) }, { diag.setDisableLlmAccountRoute(context, true) }),
            Restore("恢复安全模式暂停的插件", "第三方插件保持暂停（扩展页可逐个启用；与账号路由组合触发或插件本身，逐个启用可区分）",
                { io.github.jackwener.dsh.core.extensions.SafeModeRequest.requestClear() },
                { io.github.jackwener.dsh.core.extensions.SafeModeRequest.request() }),
            Restore("恢复 WorkBuddy provider", "WorkBuddy 模型不可用",
                { diag.setDisableWorkbuddy(context, false) }, { diag.setDisableWorkbuddy(context, true) }),
        )
        val kept = mutableListOf<String>(); val culprits = mutableListOf<String>()
        for ((i, r) in restores.withIndex()) {
            onProgress("正在自动恢复第 ${i + 1}/${restores.size} 项：${r.label}（内核 $ver）…" +
                if (culprits.isEmpty()) "" else "\n已确认凶手：" + culprits.joinToString("；"))
            r.apply()
            if (r.label.contains("deepseek-account")) {
                // Init-stage bisection (patch 25): catalog stage 1 still
                // crashed, so isolate registration sub-steps with the catalog
                // request off (stage 1), init 0 -> 5 cumulative skips. First
                // survivor kept; then catalog stage 4 probe for the badge.
                // Plugins stay safe-mode paused during this trial, so a crash
                // here is the route alone, not a plugin combination; the
                // plugin restore below is tried separately afterwards.
                var keptStage: Int? = null
                var lastDetail = ""
                diag.setCatalogStage(context, 1)
                for (stage in 0..5) {
                    diag.setAccountInitStage(context, stage)
                    onProgress("账号路由初始化逐段定位：试初始化阶段 $stage/5（内核 $ver）…" +
                        if (culprits.isEmpty()) "" else "\n已确认凶手：" + culprits.joinToString("；"))
                    val t = tryKernel(target.id, backup = false)
                    if (!t.ok) { lastDetail = "初始化阶段 $stage ${if (t.crashed) "仍崩" else "初始化失败"}：${t.detail}"; continue }
                    val probe = probeCatalog(1)
                    if (!probe.ok) {
                        lastDetail = "初始化阶段 $stage 探针${if (probe.crashed) "仍崩" else "失败"}：${probe.detail}"
                        mutex.withLock { shutdownLocked() }; continue
                    }
                    keptStage = stage
                    diag.setAccountInitValidatedStage(context, stage)
                    val cost = when (stage) {
                        0 -> "全开"
                        1 -> "跳过任务取消监听"
                        2 -> "跳过任务取消+auth连接"
                        3 -> "跳过任务取消+auth连接+目录注册"
                        4 -> "跳过任务取消+auth连接+目录注册，目录缓存延迟创建"
                        else -> "路由未注册，走 deepseek-official"
                    }
                    kept += "账号模型路由 deepseek-account 停在初始化阶段 $stage（$cost）"
                    break
                }
                if (keptStage == null) {
                    r.revert(); diag.setAccountInitStage(context, 0); diag.setAccountInitValidatedStage(context, -1)
                    culprits += "${r.label}（初始化六阶段全失败，$lastDetail，代价：${r.cost}）"
                } else if (keptStage < 5) {
                    // Route alive: try full catalog decoupling for the badge.
                    diag.setCatalogStage(context, 4)
                    val t = tryKernel(target.id, backup = false)
                    val probe = if (t.ok) probeCatalog(4) else null
                    if (probe?.ok == true) {
                        if (probe.exercised) diag.setCatalogValidatedStage(context, 4)
                        kept += "目录阶段 4 已恢复" + (probe.badge?.let { "，1214 徽标链已到（快照 $it）" } ?: "（徽标未到：${probe.detail}）")
                    } else {
                        diag.setCatalogStage(context, 1)
                        kept += "目录保持阶段 1（禁目录请求，1214 徽标拉不到）"
                        mutex.withLock { shutdownLocked() }
                    }
                } else {
                    diag.setCatalogStage(context, 4)
                }
                continue
            }
            val t = tryKernel(target.id, backup = false)
                    if (!t.ok) { lastDetail = "阶段 $stage ${if (t.crashed) "仍崩" else "初始化失败"}：${t.detail}"; continue }
                    val probe = probeCatalog(stage)
                    if (probe.ok) {
                        keptStage = stage
                        if (probe.exercised) diag.setCatalogValidatedStage(context, stage)
                        kept += "账号模型路由 deepseek-account 已恢复，停在目录阶段 $stage" +
                            (probe.badge?.let { "，1214 徽标链已到（快照 $it）" } ?: "（徽标未到：${probe.detail}）")
                        break
                    }
                    lastDetail = "阶段 $stage 目录探针${if (probe.crashed) "仍崩" else "失败"}：${probe.detail}"
                    mutex.withLock { shutdownLocked() }
                }
                if (keptStage == null) {
                    r.revert(); diag.setCatalogStage(context, 4); diag.setCatalogValidatedStage(context, 0)
                    culprits += "${r.label}（四阶段全失败，$lastDetail，代价：${r.cost}）"
                }
                continue
            }
            val t = tryKernel(target.id, backup = false)
            if (t.ok) kept += r.label
            else { r.revert(); culprits += "${r.label}（${if (t.crashed) "仍崩" else "初始化失败"}，代价：${r.cost}）" }
        }
        // Final start in the minimal state (last trial may have left it
        // stopped); trial crashes must not leave the breaker open.
        restarts.recordHealthy()
        if (_state.value != EngineState.Ready) runCatching { restartActiveKernel() }
        if (_state.value != EngineState.Ready) {
            // Last resort self-heal: route off + plugins paused + official.
            diag.setDisableLlmAccountRoute(context, true)
            io.github.jackwener.dsh.core.extensions.SafeModeRequest.request()
            restarts.recordHealthy()
            runCatching { restartActiveKernel() }
        }
        val msg = if (culprits.isEmpty())
            "正式版已恢复全部：$ver 正常启动，1214 徽标链、账号路由（目录阶段 ${diag.catalogStage(context)}）、插件、WorkBuddy 都恢复"
        else
            "正式版已定最小可用状态：$ver 能启动。真正触发崩溃的是：" + culprits.joinToString("；") +
                "。其余已恢复：" + kept.joinToString("、")
        diag.setRestoreDone(context, true); diag.setRestoreSummary(context, msg); onProgress(msg)
        return msg
    }

    /** Restart whatever kernel the active pointer names (post-diagnosis restore). */
    suspend fun restartActiveKernel() {
        mutex.withLock {
            shutdownLocked()
            startLocked(settings.current(), secrets.read() != null)
        }
    }

    /** Hard stop: the SDK has no cancel method, so stopping a turn means stopping the process. */
    suspend fun stop() { mutex.withLock { shutdownLocked() }; keepAlive() }

    /** Asks Node to exit and waits for the `:engine` process to die so the next start gets a fresh one. */
    private suspend fun shutdownLocked() {
        val dying = death
        expectedExit = generation
        runCatching { withTimeout(3_000) { sdk?.request("shutdown") } }
        teardown(generation)
        if (dying != null && withTimeoutOrNull(5_000) { dying.await() } == null) killEngineProcess()
    }

    /** Last resort for a wedged `:engine` process (Node can start only once per process). */
    private fun killEngineProcess() {
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        am.runningAppProcesses?.filter { it.processName == context.packageName + ":engine" }?.forEach {
            Log.w(TAG, "killing engine process ${it.pid}")
            android.os.Process.killProcess(it.pid)
        }
    }

    fun notifyCapabilitiesChanged() {
        scope.launch { runCatching { bridge?.notify("capability/changed") } }
    }

    /**
     * The `:engine` process of [gen] went away unexpectedly. Three signals report it (the SDK
     * pipe's EOF, the binder death link, onServiceDisconnected) on different threads; only the
     * first counts, so one crash is one RestartPolicy failure and one onEngineLost.
     */
    private fun onEngineGone(gen: Int) {
        val peer: JsonRpcPeer
        val retryInMs: Long?
        synchronized(this) {
            peer = sdk ?: return
            if (gen != generation || gen == expectedExit) return
            Log.w(TAG, "engine gen $gen channel closed")
            teardown(gen)
            retryInMs = restarts.recordFailure()
        }
        scope.launch {
            // A binder-death signal can beat the pipe's EOF: let the dead channel's buffered tail
            // (events the process wrote before it died) reach SessionStore before the loss does.
            withTimeoutOrNull(2_000) { peer.closed.await() }
            sessions.get().onEngineLost(gen, retryInMs)
            // 引擎常驻: come back after the same backoff even when no conversation was running.
            if (retryInMs != null) scope.launch { delay(retryInMs); keepAlive() }
            delay(2_000) // let the system record the exit reason
            EngineDiagnostics.collectExitInfo(context)
        }
    }

    private fun teardown(retire: Int) {
        retiredGeneration = maxOf(retiredGeneration, retire)
        // Every request this generation is still serving (approval cards, device tool calls, unlock
        // waits) is void now: cancel them so nothing acts later or answers into a dead pipe (EngineCalls).
        val cause = EngineCallCancelled("engine generation $retire ended")
        sdk?.cancelRequests(cause); bridge?.cancelRequests(cause)
        sdk = null; bridge = null
        activeRoute = null
        account.get().onEngineStopped()
        capabilities.get().detach()
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
        context.stopService(Intent(context, EngineService::class.java))
        _state.value = EngineState.Stopped
    }

    private suspend fun bind(gen: Int, keepAlive: Boolean): IEngineService {
        val deferred = CompletableDeferred<IEngineService>()
        val died = CompletableDeferred<Unit>().also { death = it }
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder) {
                binder.linkToDeath({ died.complete(Unit); onEngineGone(gen) }, 0)
                deferred.complete(IEngineService.Stub.asInterface(binder))
            }
            override fun onServiceDisconnected(name: ComponentName?) { died.complete(Unit); onEngineGone(gen) }
        }
        val intent = Intent(context, EngineService::class.java)
        try {
            // The extra picks the service's restart mode (EngineKeepAlive.startMode); bindService ignores it.
            context.startForegroundService(Intent(intent).putExtra(EngineKeepAlive.EXTRA_KEEP_ALIVE, keepAlive))
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+) extends IllegalStateException; older
            // releases throw a plain IllegalStateException for background starts.
            death = null
            throw EngineBackgroundStartException(e)
        }
        // No BIND_AUTO_CREATE: the started (START_NOT_STICKY) service alone keeps :engine alive. An
        // auto-create binding makes ActivityManager schedule its own restart of a crashed service
        // (1 s, then ×4 per crash, ≥10 s apart); while that restart is pending every new
        // startForegroundService/bindService waits for it, which delayed AC8 recovery by 10–25 s.
        // Restarts are RestartPolicy's job, so a crash must leave nothing scheduled in the system.
        // 引擎常驻 is the exception: there the service is START_STICKY, so Android re-creates it even
        // when :main is gone too (EngineService then asks :main to start Node again).
        check(context.bindService(intent, conn, Context.BIND_IMPORTANT)) { "bind failed" }
        connection = conn
        return withTimeout(20_000) { deferred.await() }
    }

    /**
     * The app's settings layer (PLUGINS-CONTRACT §1): `$DSH_HOME/android/app-layer.patch.yml`, which the engine entry
     * passes to dsh as a `--patch` overlay above every other layer. The profile's own `cordis.patch.yml` belongs to dsh
     * (plugin manager, config editor). Written atomically, only when it changed.
     */
    private fun writeProfilePatch(text: String) {
        val dir = File(context.filesDir, "dsh-home/android").apply { mkdirs() }
        val f = File(dir, "app-layer.patch.yml")
        if (f.exists() && f.readText() == text) return
        val tmp = File(dir, "app-layer.patch.yml.tmp")
        tmp.writeText(text)
        check(tmp.renameTo(f)) { "could not write ${f.path}" }
    }

    private fun environment(apiKey: String?, providerKeys: Map<String, String>) = Bundle().apply {
        startedTz = TimeZone.getDefault().id
        startedLocale = Locale.getDefault().toLanguageTag()
        val files = context.filesDir
        putString("DSH_HOME", File(files, "dsh-home").path)
        putString("HOME", File(files, "home").path)
        putString("TMPDIR", File(context.cacheDir, "tmp").path)
        putString("SHELL", "/system/bin/sh")
        putString("PATH", "${File(files, "bin").path}:/system/bin:/system/xbin")
        putString("DSH_NATIVE_DIR", context.applicationInfo.nativeLibraryDir)
        // The node launcher for engine children: bundled pnpm, npm stdio MCP servers (PLUGINS-CONTRACT §1).
        putString("DSH_NODE_BIN", File(context.applicationInfo.nativeLibraryDir, "libdshnode.so").path)
        apiKey?.let { putString("DEEPSEEK_API_KEY", it) }
        providerKeys.forEach { (env, key) -> putString(env, key) }
        putString("DSH_ANDROID_PACKAGE", context.packageName)
        putString("DSH_ANDROID_LOCALE", startedLocale)
        // Node otherwise runs in UTC (local time for the model, daily budget at local midnight).
        // DSH_ANDROID_TZ lets the bundle's preload re-apply it where AT_SECURE makes Node drop TZ.
        putString("TZ", startedTz)
        putString("DSH_ANDROID_TZ", startedTz)
        putString("NODE_OPTIONS", "--max-old-space-size=1536")
        putString("DSH_TELEMETRY_DISABLED", "1")
        putString("NARB_DISABLE_NATIVE_CACHE", "1")
        io.github.jackwener.dsh.core.extensions.SafeModeRequest.take(context, restarts.open)?.let { putString(io.github.jackwener.dsh.core.extensions.SafeModeRequest.ENV, it) }
    }

    private fun Bundle.pfd(key: String): ParcelFileDescriptor =
        @Suppress("DEPRECATION") (getParcelable<ParcelFileDescriptor>(key) ?: error("missing $key"))

    private companion object {
        const val TAG = "EngineManager"
        const val IDLE_MS = 5 * 60_000L
    }
}
