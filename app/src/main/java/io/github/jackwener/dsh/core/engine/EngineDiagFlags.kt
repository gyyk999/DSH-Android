package io.github.jackwener.dsh.core.engine

import android.content.Context

/**
 * Diagnostic V8 flags for the 0.3 signal-11 bisection (2026-12-18): single-flag
 * toggles, cheapest first, so the minimal-cost combination that boots can be
 * found on device without reinstalling. Flags go in argv (NODE_OPTIONS refuses
 * V8 flags). All off = stock JIT. Never enable the whole compatibility set.
 * Verified accepted by node --v8-options / launch test on Node 24:
 * --single-threaded, --no-maglev, --no-concurrent-recompilation,
 * --no-sparkplug, --regexp-interpret-all, --liftoff-only.
 * (--no-wasm-trap-handler is not a Node 24 flag; --liftoff-only covers wasm.)
 */
object EngineDiagFlags {
    val FLAGS = listOf(
        "--single-threaded" to "单线程（关并发编译/GC，JIT 全保留）",
        "--no-maglev" to "关 Maglev 优化层",
        "--no-concurrent-recompilation" to "关并发优化编译",
        "--no-sparkplug" to "关 Sparkplug 基础 JIT",
        "--regexp-interpret-all" to "正则全解释执行",
        "--liftoff-only" to "Wasm 只用 Liftoff",
        "--no-turbofan" to "关 TurboFan 优化层（诊断对照）",
    )
    /** Upstream compatibility set; diagnosis only, never a default (2026-12-18 round 2). */
    val COMPAT = listOf("--no-sparkplug", "--no-maglev", "--no-turbofan", "--regexp-interpret-all", "--liftoff-only")
    /** The six single flags already proven insufficient alone on device. */
    val SIX = FLAGS.take(6).map { it.first }
    private fun prefs(c: Context) = c.getSharedPreferences("engine_diag_flags", Context.MODE_PRIVATE)
    fun enabled(c: Context): List<String> = FLAGS.map { it.first }.filter { prefs(c).getBoolean(it, false) }
    fun isOn(c: Context, flag: String) = prefs(c).getBoolean(flag, false)
    fun set(c: Context, flag: String, on: Boolean) = prefs(c).edit().putBoolean(flag, on).commit()
    /** Exactly one flag on (auto-diagnosis bisection); null = all off. */
    fun setOnly(c: Context, flag: String?) = setFlags(c, listOfNotNull(flag))
    /** Exactly [flags] on, the rest off (auto-diagnosis combinations). */
    fun setFlags(c: Context, flags: Collection<String>) {
        val e = prefs(c).edit()
        FLAGS.forEach { e.putBoolean(it.first, it.first in flags) }
        e.commit()
    }
    // Round 2 (2026-12-18): disable the office-kit/tool-document rows (the
    // dsh-office-kit -> libreoffice-kit -> koffi native chain, prime suspect)
    // via app-layer patch rows written by EngineManager.profilePatch.
    fun disableOffice(c: Context) = prefs(c).getBoolean("disable_office", false)
    fun setDisableOffice(c: Context, on: Boolean) = prefs(c).edit().putBoolean("disable_office", on).commit()

    // Round 3 (2026-12-18): boot reaches runCli returned (heap 63MB) and dies
    // after it, last log line the DeepSeek /models listing timing out after
    // 1 ms. Steps isolate post-boot triggers via app-layer patch rows
    // (EngineManager.profilePatch); row ids verified in the staged 0.3 tree:
    // llm-deepseek / llm-deepseek-account (dsh-base), android-account
    // (bundle-android), llm-service-lite providers (workbuddy).
    /** Listing deadline override for both DeepSeek routes; 0 = default fix (5000). */
    fun modelsTimeoutMs(c: Context) = prefs(c).getInt("models_timeout_ms", 0)
    fun setModelsTimeoutMs(c: Context, ms: Int) = prefs(c).edit().putInt("models_timeout_ms", ms).commit()
    /** Drop the workbuddy provider from the app-layer patch (round 3 step b). */
    fun disableWorkbuddy(c: Context) = prefs(c).getBoolean("disable_workbuddy", false)
    fun setDisableWorkbuddy(c: Context, on: Boolean) = prefs(c).edit().putBoolean("disable_workbuddy", on).commit()
    /** Disable android-account + llm-deepseek-account, force deepseek-official (step d). */
    fun disableAccountRoute(c: Context) = prefs(c).getBoolean("disable_account_route", false)
    fun setDisableAccountRoute(c: Context, on: Boolean) = prefs(c).edit().putBoolean("disable_account_route", on).commit()
    /** Clear every round-2/3 diagnostic switch (all-fail rollback / interrupt). */
    fun clearAll(c: Context) {
        setFlags(c, emptyList()); setDisableOffice(c, false)
        setModelsTimeoutMs(c, 0); setDisableWorkbuddy(c, false); setDisableAccountRoute(c, false)
    }
}
