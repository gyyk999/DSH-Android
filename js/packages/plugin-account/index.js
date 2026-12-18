// @dsh-android/plugin-account — DeepSeek account login for the phone
// (docs/ENGINE-CONTRACT.md §2.4).
//
// dsh-base already mounts the account stack: `deepseek-account`
// (@deepseek-ai/dsh-deepseek-account-platform: system-browser OAuth + PKCE
// against platform.deepseek.com, grant in the local credential store,
// resolveToken for model/search requests, profile/balance, expiry, sign-out)
// and the `deepseek-account` model route (@deepseek-ai/dsh-llm-deepseek-account).
// Two things are missing in an SDK composition, and this plugin adds them:
//
// 1. The Host webServer the provider registers `/oauth/callback` on. Here it is
//    a loopback-only server (127.0.0.1, OS-assigned port, opened on the first
//    sign-in) whose completion page sends the Custom Tab back to the app.
// 2. The account RPC surface. dsh's AccountController is a Typert Remote for the
//    Web gateway; the phone talks the SDK JSON-RPC channel, so the same
//    operations are contributed as SDK methods through the `sdkExtensions`
//    service (patch 10) and account events become SDK notifications.
//
// Methods (app → engine), params/results are JSON:
//   account/state                    → AccountView
//   account/details      {client?}   → { profile, balance }       (null fields when signed out)
//   account/sign-in/start {client?}  → AccountView                (attempt.phase 'initializing')
//   account/sign-in/cancel {attemptId} → AccountView
//   account/sign-out     {client?}   → AccountView
//   account/tasks/running            → { running: boolean }
//   deepseek/models                  → { models: [{id,name,description?,badge?}] }
// Notifications (engine → app):
//   account.changed {view}  account.session-expired {}  account.signed-out {}
//   account.model-sign-in-required {}  account.callback {result}
import { APP_IDENTITY } from '@deepseek-ai/dsh-llm'
import { createLoopbackServer } from './loopback.js'

export const name = 'android-account'
// No hard `inject` on deepseekAccount: gating apply() on it meant the whole
// account + WorkBuddy SDK surface vanished (`unknown … SDK runtime method:
// workbuddy/oauth/start`) whenever the account provider fiber was pending or
// failed — e.g. after a newer engine build migrated the shared profile data
// and the provider came up slow or not at all, while loader.await() in the
// SDK server had already settled. WorkBuddy methods never needed the account
// service (only the loopback server), and account methods resolve it lazily
// per call, so registration is unconditional and immediate.
export const inject = []

function log(level, message) {
  process.stderr.write(`[android-account] ${level === 'info' ? '' : level + ': '}${message}\n`)
}

const str = v => typeof v === 'string' && v.length > 0 ? v : undefined

/** The AccountClientMetadata dsh derives the Platform client headers from. */
export function clientMetadata(raw, fallbackLocale) {
  const offset = raw?.timezoneOffsetSeconds
  return {
    version: str(raw?.version) ?? APP_IDENTITY.version,
    locale: str(raw?.locale) ?? (fallbackLocale || 'en'),
    timezoneOffsetSeconds: Number.isSafeInteger(offset) ? offset : -new Date().getTimezoneOffset() * 60,
  }
}

/** Client-safe projection of the account state (already credential-free in dsh; copied defensively). */
export function viewOf(state) {
  const attempt = state?.attempt
  return {
    status: state?.status === 'credential-stored' ? 'credential-stored' : 'signed-out',
    links: { usageUrl: state?.links?.usageUrl ?? null, topUpUrl: state?.links?.topUpUrl ?? null },
    attempt: attempt == null ? null : {
      id: attempt.id,
      phase: attempt.phase,
      ...attempt.authorizeUrl === undefined ? {} : { authorizeUrl: attempt.authorizeUrl },
      ...attempt.expiresAt === undefined ? {} : { expiresAt: attempt.expiresAt },
      ...attempt.errorCode === undefined ? {} : { errorCode: attempt.errorCode },
    },
  }
}

export function apply(ctx, config = {}) {
  const account = () => {
    const svc = ctx.get('deepseekAccount')
    if (!svc) throw new Error('DeepSeek account service is not available yet (deepseek-account provider not running)')
    return svc
  }
  const locale = () => str(config.locale) ?? process.env.DSH_ANDROID_LOCALE ?? 'en'
  const notify = (method, params = {}) => ctx.emit('sdk-extensions/notify', method, params)

  // ── 1. loopback callback server (the provider's `webServer`) ──────────────
  const loopback = createLoopbackServer({
    locale,
    scheme: str(config.appScheme) ?? 'dsh-android',
    appPackage: str(config.appPackage) ?? str(process.env.DSH_ANDROID_PACKAGE),
    onComplete: result => notify('account.callback', { result }),
    log: m => log('warn', m),
  })
  ctx.provide('webServer', loopback)
  ctx.effect(() => () => loopback.close(), 'android-account: loopback server')

  // ── 2. SDK methods ─────────────────────────────────────────────────────────
  const details = async (client) => {
    const read = async (query) => {
      try { return await query() } catch (error) {
        log('warn', `account read failed: ${error?.code ?? error?.message ?? error}`)
        return { status: 'failed' }
      }
    }
    const [profile, balance] = await Promise.all([
      read(() => account().getProfile(client)),
      read(() => account().getBalance(client)),
    ])
    return { profile: profile ?? null, balance: balance ?? null }
  }
  const methods = new Map([
    ['account/state', async () => viewOf(await account().getState())],
    ['account/details', params => details(clientMetadata(params?.client, locale()))],
    ['account/sign-in/start', async (params) => {
      const fresh = loopback.port === undefined
      const origin = await loopback.listen()
      if (fresh) log('info', `login callback server on ${origin}`)
      return viewOf(await account().startSignIn(clientMetadata(params?.client, locale()), origin, 'web'))
    }],
    ['account/sign-in/cancel', async (params) => {
      if (typeof params?.attemptId !== 'string') throw new TypeError('account/sign-in/cancel requires an attemptId string')
      return viewOf(await account().cancelSignIn(params.attemptId))
    }],
    ['account/sign-out', async params => viewOf(await account().signOut(clientMetadata(params?.client, locale())))],
    ['account/tasks/running', () => ({ running: ctx.get('deepseekAccount')?.hasRunningAccountTasks?.() ?? false })],
    ['deepseek/models', params => deepseekModels(params)],
    // WorkBuddy plugin sign-in bridge: the plugin registers its OAuth route on
    // this same loopback webServer, but its settings card is web-only, so the
    // phone has no entry. Proxy start/poll through the SDK channel; the plugin
    // itself persists the credential into its vault on a successful poll.
    ['workbuddy/oauth/start', params => workbuddyOAuth('start', params)],
    ['workbuddy/oauth/poll', params => workbuddyOAuth('poll', params)],
    ['workbuddy/status', params => workbuddyStatus(params)],
    ['workbuddy/checkin', params => workbuddyRoute('POST', '/plugins/dsh-connect-workbuddy/checkin', params)],
    ['workbuddy/models/refresh', params => workbuddyRoute('POST', '/plugins/dsh-connect-workbuddy/models/refresh', params)],
    ['workbuddy/save', params => workbuddySave(params)],
  ])

  // DeepSeek's own catalog (account route first, then the API-key route):
  // the /models listing carries the snapshot badge (e.g. "1214") and
  // description the desktop selector shows. The phone UI hardcoded the two
  // model names and never read this catalog, so a new snapshot never showed.
  //
  // Catalog audit (2026-12-18, engine 0.3.0-rc.3 sources read in full):
  // - Duplicate registration: none. android-account registers no llm route
  //   (only sdkExtensions + the bail channel); llm-deepseek-account /
  //   llm-deepseek-api-key each registerAdapter + registerConfigurableProviders
  //   once, and dsh-llm throws DUPLICATE_ADAPTER / DUPLICATE_DIRECTORY
  //   all-or-nothing on a second registration, disposed with the fiber.
  // - Upstream already single-flights per route: ModelListingCache has
  //   generation, AbortController, credential-scope rescope, last-known-good
  //   retention, a 10 min background refresh timer and dispose-abort. What it
  //   does NOT decouple is connect(): resolveModel/prepareCall (initialize)
  //   awaited catalog.view(), so the first listing sat on the startup path.
  //   Patch 24 fixes that per stage; this plugin fixes the phone side.
  // - Shared mutable state: the cache retains the parsed listing object, but
  //   discoverModels/LlmRuntime.listModels detach per call; the merge below
  //   builds fresh frozen objects and swaps one snapshot reference atomically.
  // - Race (pre-fix): every deepseek/models call merged both routes itself,
  //   so concurrent menu opens duplicated merge + warn work (network stayed
  //   single-flight upstream). Now one refresh at a time, callers never wait.
  // - Warn source: "[android-account] warn: deepseek catalog <route> failed"
  //   is the catch below. An upstream listing HTTP failure does NOT throw
  //   here (the cache warns once per failing streak as
  //   "[llm-deepseek-account] model listing ... failed" and returns the
  //   built-in catalog); repeated android-account warns mean listModels
  //   itself threw (credential resolution, missing route registration, or
  //   catalog validation) on repeated calls.
  //
  // Stages (DSH_CATALOG_STAGE, set by the app per engine start; patch 24
  // reads the same variable in the route plugins):
  //   1 route on, no catalog request anywhere; built-in snapshot only
  //   2 request both routes, publish nothing into the snapshot
  //   3 pure-JS snapshot replacement here; connect still waits upstream
  //   4 full logic: connect never waits, background refresh, snapshot swap,
  //     llm/models-updated re-reads (default)
  // Auto-restore tries 4 -> 3 -> 2 -> 1 and keeps the first stage that
  // survives a forced catalog probe; no manual flight-mode step.
  const catalogStage = [1, 2, 3, 4].includes(config.catalogStage)
    ? config.catalogStage
    : ([1, 2, 3, 4].includes(Number(process.env.DSH_CATALOG_STAGE)) ? Number(process.env.DSH_CATALOG_STAGE) : 4)
  const freezeModel = m => Object.freeze({ ...m, ...(m.badge ? { badge: Object.freeze({ ...m.badge }) } : {}) })
  const BUILTIN_MODELS = Object.freeze([
    freezeModel({ id: 'deepseek-flash', name: 'DeepSeek-V4.1-Flash' }),
    freezeModel({ id: 'deepseek-v4-pro', name: 'DeepSeek-V4-Pro' }),
  ])
  // One immutable snapshot object, replaced in a single assignment: readers
  // always see a consistent {models, routes} pair, never a half-merge.
  let snapshot = Object.freeze({ models: BUILTIN_MODELS, routes: Object.freeze([]), loadedAt: 0, generation: 0 })
  let inflight = null
  let inflightController = null
  let generation = 0
  let failures = 0
  let nextRefreshAt = 0
  let disposed = false
  ctx.effect(() => () => {
    disposed = true
    generation += 1
    inflightController?.abort(new Error('android-account disposed'))
  }, 'android-account: catalog refresh')

  // Never waits: built-in / last-known-good snapshot at once, refresh in the
  // background (single-flight). params.force (user tap / auto-restore probe)
  // bypasses the failure backoff, not a fresh badge-carrying snapshot.
  function deepseekModels(params) {
    maybeRefreshCatalog({ force: params?.force === true })
    return {
      models: snapshot.models,
      routes: snapshot.routes,
      stage: catalogStage,
      refreshing: inflight !== null,
      generation: snapshot.generation,
      loadedAt: snapshot.loadedAt,
    }
  }
  function maybeRefreshCatalog({ force = false, upstream = false } = {}) {
    if (disposed || catalogStage === 1 || inflight) return
    const now = Date.now()
    const fresh = snapshot.loadedAt > 0 && now - snapshot.loadedAt < 300_000
    if (fresh && !upstream) return
    if (!force && !upstream && now < nextRefreshAt) return
    startCatalogRefresh()
  }
  function startCatalogRefresh() {
    const gen = ++generation
    const controller = new AbortController()
    inflightController = controller
    // Bounded wait: upstream listing deadline is 5 s (30 s in diagnosis);
    // aborting abandons our wait, the shared upstream load keeps its own
    // deadline, and the generation guard drops any late result.
    const timer = setTimeout(() => controller.abort(new Error('catalog refresh deadline')), 35_000)
    timer.unref?.()
    const run = refreshCatalogOnce(gen, controller.signal)
      .catch(error => log('warn', `deepseek catalog refresh failed: ${error?.message ?? error}`))
      .finally(() => {
        clearTimeout(timer)
        if (inflight === run) inflight = null
        if (inflightController === controller) inflightController = null
      })
    inflight = run
  }
  async function listRoute(llm, route, signal) {
    // Patch 24 threads the signal into ModelListingCache.view; the race also
    // bounds kernels/adapters that ignore it.
    let onAbort
    const aborted = new Promise((_, reject) => {
      onAbort = () => reject(signal.reason ?? new Error('catalog refresh aborted'))
      if (signal.aborted) onAbort()
      else signal.addEventListener('abort', onAbort, { once: true })
    })
    try {
      return await Promise.race([llm.listModels(route, signal), aborted])
    } finally {
      signal.removeEventListener('abort', onAbort)
    }
  }
  async function refreshCatalogOnce(gen, signal) {
    const llm = ctx.get('llm')
    if (!llm?.listModels) {
      publishCatalog(snapshot.models, [{ route: 'llm', count: 0, error: 'llm service unavailable' }], snapshot.loadedAt, gen, false)
      nextRefreshAt = Date.now() + 60_000
      return
    }
    // The badge shape varies by route/build: {text:{zh,en},tone}, {label},
    // a bare string, or nested under client_metadata["deepseek-harness"].
    const localized = (v) => {
      if (typeof v === 'string' && v) return v
      if (v && typeof v === 'object') return v['zh-cn'] ?? v.zh ?? v.en ?? Object.values(v).find(x => typeof x === 'string' && x)
      return undefined
    }
    const badgeOf = (m) => {
      const raw = m.badge ?? m.client_metadata?.['deepseek-harness']?.badge ?? m.clientMetadata?.['deepseek-harness']?.badge
        ?? m.metadata?.badge ?? m.meta?.badge
      const label = localized(raw?.text ?? raw?.label ?? raw?.name ?? raw)
      return label ? { label, tone: raw?.tone ?? 'neutral' } : undefined
    }
    // Merge BOTH routes: the account route can list models without badges
    // while the official route carries them (and vice versa). Breaking after
    // the first non-empty route was why the phone never showed 1214.
    const byId = new Map()
    const routes = []
    let anyListed = false
    let anyError = false
    for (const route of ['deepseek-account', 'deepseek-official']) {
      let listed
      try {
        listed = await listRoute(llm, route, signal)
      } catch (error) {
        if (gen !== generation || disposed) return
        anyError = true
        if (route === 'deepseek-account') {
          failures += 1
          const status = error?.failure?.status ?? error?.status
          const noRetry = status === 401 || status === 403 || /HTTP_(401|403)/.test(String(error?.code ?? ''))
          // 401/403: credentials will not fix themselves; do not retry for
          // an hour (a sign-in change or a forced probe resets this).
          nextRefreshAt = Date.now() + (noRetry ? 3_600_000 : Math.min(300_000, 15_000 * 2 ** (failures - 1)))
        }
        log('warn', `deepseek catalog ${route} failed (stage ${catalogStage} gen ${gen}): ${error?.code ?? error?.message ?? error}`)
        routes.push({ route, count: 0, error: String(error?.code ?? error?.message ?? error).slice(0, 200) })
        continue
      }
      if (gen !== generation || disposed) return
      routes.push({
        route,
        count: (listed ?? []).length,
        badges: (listed ?? []).map(m => badgeOf(m)?.label).filter(Boolean),
      })
      if ((listed ?? []).length > 0) anyListed = true
      for (const m of listed ?? []) {
        if (!m?.id || byId.has(m.id) && badgeOf(m) === undefined) continue
        const prev = byId.get(m.id)
        const badge = badgeOf(m) ?? prev?.badge
        const description = localized(m.description) ?? prev?.description
        byId.set(m.id, {
          id: m.id,
          name: localized(m.name) ?? prev?.name ?? m.id,
          ...(description ? { description } : {}),
          ...(badge ? { badge } : {}),
        })
      }
    }
    if (gen !== generation || disposed) return
    if (catalogStage === 2) {
      // Request happened, registry/snapshot untouched (status routes only).
      if (anyListed) nextRefreshAt = Math.max(nextRefreshAt, Date.now() + 300_000)
      publishCatalog(snapshot.models, routes, snapshot.loadedAt, gen, false)
      return
    }
    if (!anyListed) {
      // Signed out / no key / both routes failed: keep the old snapshot,
      // publish only the status, and do not hammer credential resolution.
      if (!anyError) nextRefreshAt = Date.now() + 60_000
      publishCatalog(snapshot.models, routes, snapshot.loadedAt, gen, false)
      return
    }
    // A partial failure keeps last-known-good entries the surviving route
    // did not list (badges included); a full success replaces wholesale.
    if (anyError) {
      for (const m of snapshot.models) if (!byId.has(m.id)) byId.set(m.id, m)
    } else {
      failures = 0
      nextRefreshAt = 0
    }
    const models = Object.freeze([...byId.values()].map(freezeModel))
    publishCatalog(models, routes, Date.now(), gen, true)
  }
  function publishCatalog(models, routes, loadedAt, gen, notifyApp) {
    if (gen !== generation || disposed) return
    snapshot = Object.freeze({
      models,
      routes: Object.freeze(routes.map(r => Object.freeze({ ...r, ...(r.badges ? { badges: Object.freeze([...r.badges]) } : {}) }))),
      loadedAt,
      generation: gen,
    })
    if (notifyApp) notify('deepseek.catalog-updated', { stage: catalogStage, generation: gen })
  }
  async function workbuddyOAuth(action, params) {
    const region = params?.region === 'global' ? 'global' : 'cn'
    const origin = await loopback.listen()
    const res = await fetch(`${origin}/plugins/dsh-connect-workbuddy/oauth?action=${action}&region=${region}`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify(action === 'poll' ? { loginId: String(params?.loginId ?? '') } : {}),
    })
    const text = await res.text()
    let body
    try { body = JSON.parse(text) } catch { body = { error: text.slice(0, 200) } }
    if (res.status === 404) return { error: 'plugin-not-installed' }
    return body
  }
  async function workbuddyRoute(method, path, params, payload) {
    const region = params?.region === 'global' ? 'global' : 'cn'
    const origin = await loopback.listen()
    const res = await fetch(`${origin}${path}?region=${region}`, {
      method,
      ...(payload === undefined ? {} : { headers: { 'content-type': 'application/json' }, body: JSON.stringify(payload) }),
    })
    const text = await res.text()
    let body
    try { body = JSON.parse(text) } catch { body = { error: text.slice(0, 200) } }
    if (res.status === 404) return { error: 'plugin-not-installed' }
    return body
  }
  // Resolve a model's promotion/tier badge against the clock (the plugin card
  // does the same at render time): absolute window + optional daily window in
  // its named zone. Returns {label, color} or undefined.
  function wbBadge(promos) {
    if (!Array.isArray(promos)) return undefined
    const now = Date.now()
    const sorted = [...promos].sort((a, b) => (b.priority ?? 0) - (a.priority ?? 0))
    for (const promo of sorted) {
      const badge = promo?.badge
      if (!badge?.label) continue
      const sch = promo.schedule
      if (sch) {
        if (sch.validFrom && now < Date.parse(sch.validFrom)) continue
        if (sch.validUntil && now >= Date.parse(sch.validUntil)) continue
        if (Array.isArray(sch.daily) && sch.daily.length > 0) {
          let hm
          try {
            hm = new Intl.DateTimeFormat('en-GB', { timeZone: sch.timezone || 'Asia/Shanghai', hour: '2-digit', minute: '2-digit', hour12: false }).format(new Date(now))
          } catch { hm = new Date(now).toTimeString().slice(0, 5) }
          const mins = t => { const [h, m] = String(t).split(':').map(Number); return h * 60 + (m || 0) }
          const cur = mins(hm)
          const inside = sch.daily.some(w => {
            const a = mins(w.start), b = mins(w.end)
            return a <= b ? cur >= a && cur < b : cur >= a || cur < b
          })
          if (!inside) continue
        }
      }
      return { label: badge.label, color: badge.color }
    }
    return undefined
  }
  // Save region settings (enabledModelIds / defaultThinkingEfforts /
  // contextBudgets) through the plugin's own Host endpoint, which merges the
  // posted slot into the live regions document.
  async function workbuddySave(params) {
    const region = params?.region === 'global' ? 'global' : 'cn'
    const value = params?.value && typeof params.value === 'object' ? params.value : {}
    return workbuddyRoute('POST', '/plugins/dsh-connect-workbuddy/__save', params, { field: 'regions', value: { [region]: value } })
  }
  // Trimmed status for the native WorkBuddy page: account, credits, check-in,
  // model roster. The plugin's full usage document is card-sized; the phone
  // page only renders these fields.
  async function workbuddyStatus(params) {
    const doc = await workbuddyRoute('GET', '/plugins/dsh-connect-workbuddy/usage', params)
    if (doc.error) return doc
    const poolAccounts = doc.pool?.accounts ?? []
    return {
      status: doc.status,
      accountName: doc.accountName ?? '',
      message: doc.message,
      credits: doc.credits ? { total: doc.credits.total, expiringSoon: doc.credits.expiringSoon } : undefined,
      creditsError: doc.creditsError,
      checkin: doc.checkin ? { todayCheckedIn: doc.checkin.todayCheckedIn === true, active: doc.checkin.active !== false } : undefined,
      checkinError: doc.checkinError,
      accounts: (doc.accounts ?? []).map(a => ({
        id: a.id, accountName: a.accountName, selected: a.selected === true,
        credits: poolAccounts.find(p => p.accountId === a.id)?.credits,
        checkedInToday: poolAccounts.find(p => p.accountId === a.id)?.checkedInToday,
        current: poolAccounts.find(p => p.accountId === a.id)?.current === true,
      })),
      models: (doc.models ?? []).map(m => ({
        id: m.id, name: m.name, creditMultiplier: m.creditMultiplier,
        contextWindow: m.contextWindow, nativeContextWindow: m.nativeContextWindow,
        maxTokens: m.maxTokens, supportsImages: m.supportsImages, busyLevel: m.busyLevel,
        badge: wbBadge(m.promos),
        reasoning: m.reasoning ? {
          supportedEfforts: m.reasoning.supportedEfforts ?? [],
          defaultEffort: m.reasoning.defaultEffort,
          canDisableThinking: m.reasoning.canDisableThinking === true,
        } : undefined,
      })),
      enabledModelIds: doc.enabledModelIds ?? [],
      offModelIds: doc.offModelIds ?? [],
      defaultThinkingEfforts: doc.defaultThinkingEfforts ?? {},
      contextBudgets: doc.contextBudgets ?? {},
    }
  }
  const extensions = { resolve: method => methods.get(method), methods: () => [...methods.keys()] }
  ctx.provide('sdkExtensions', extensions)
  // Same bail channel plugin-guard/plugin-mode/plugin-extensions use, so the
  // methods resolve even if another plugin ever provides `sdkExtensions`.
  ctx.on('sdk-extensions/resolve', method => methods.get(method))

  // ── 3. notifications ──────────────────────────────────────────────────────
  if (catalogStage === 4) {
    ctx.on('llm/models-updated', (provider) => {
      if (provider === 'deepseek-account' || provider === 'deepseek-official') {
        nextRefreshAt = 0
        maybeRefreshCatalog({ upstream: true })
      }
    })
  }
  ctx.on('deepseek-account/session-expired', () => notify('account.session-expired'))
  ctx.on('deepseek-account/signed-out', () => notify('account.signed-out'))
  ctx.on('deepseek-account/model-sign-in-required', () => notify('account.model-sign-in-required'))
  // The state stream starts whenever the account service appears (it may lag
  // this plugin now that apply() is not gated on it) and restarts if the
  // provider fiber is replaced.
  ctx.inject(['deepseekAccount'], (child) => {
    const lifetime = new AbortController()
    ;(async () => {
      for await (const state of child.deepseekAccount.watch(lifetime.signal)) {
        notify('account.changed', { view: viewOf(state) })
        if (state?.status === 'credential-stored') {
          failures = 0
          nextRefreshAt = 0
          maybeRefreshCatalog({ force: true })
        }
      }
    })().catch(error => { if (!lifetime.signal.aborted) log('warn', `account stream ended: ${error?.message ?? error}`) })
    child.effect(() => () => lifetime.abort(), 'android-account: state stream')
  })
}
