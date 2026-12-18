// node --test js/test/plugin-account.test.mjs
//
// Regression guard for the WorkBuddy login breakage: a `body` parameter /
// `let body` redeclaration made plugin-account/index.js a SyntaxError, so the
// whole plugin failed to load and every account/* + workbuddy/* SDK method
// answered `unknown DeepSeek Harness SDK runtime method`. Importing the module
// here (with its two engine imports stubbed) fails the same way if that class
// of breakage returns, and the fake-context checks pin the registration
// contract: methods resolve immediately, with no deepseekAccount service.
import test from 'node:test'
import assert from 'node:assert/strict'
import { register } from 'node:module'

// Stub the engine-only imports before loading the plugin.
register('data:text/javascript,' + encodeURIComponent(`
  export async function resolve(specifier, context, next) {
    if (specifier === '@deepseek-ai/dsh-llm')
      return { url: 'data:text/javascript,export const APP_IDENTITY = { version: "0.0.0-test" }', shortCircuit: true }
    if (specifier === '@deepseek-ai/dsh-deepseek-account')
      return { url: 'data:text/javascript,export const isRunningAccountTask = () => false', shortCircuit: true }
    return next(specifier, context)
  }
`))

const plugin = await import('../packages/plugin-account/index.js')

function fakeCtx(services = {}) {
  const provided = new Map()
  const listeners = new Map()
  const effects = []
  const ctx = {
    provided, listeners, effects,
    get: name => services[name],
    provide: (name, value) => provided.set(name, value),
    on: (event, fn) => { listeners.set(event, [...(listeners.get(event) ?? []), fn]) },
    emit: () => {},
    effect: (fn) => { const cleanup = fn(); if (typeof cleanup === 'function') effects.push(cleanup) },
    inject: (names, fn) => {
      if (names.every(n => services[n] !== undefined)) {
        const child = { ...ctx, ...Object.fromEntries(names.map(n => [n, services[n]])) }
        fn(child)
      }
    },
  }
  return ctx
}

test('plugin-account loads and registers every SDK method without deepseekAccount', async () => {
  assert.deepEqual(plugin.inject, [])
  const ctx = fakeCtx()
  plugin.apply(ctx, {})
  const extensions = ctx.provided.get('sdkExtensions')
  assert.ok(extensions, 'sdkExtensions provided')
  for (const method of [
    'account/state', 'account/details', 'account/sign-in/start', 'account/sign-in/cancel',
    'account/sign-out', 'account/tasks/running',
    'workbuddy/oauth/start', 'workbuddy/oauth/poll', 'workbuddy/status',
    'workbuddy/checkin', 'workbuddy/models/refresh', 'workbuddy/save', 'deepseek/models',
  ]) {
    assert.equal(typeof extensions.resolve(method), 'function', `${method} resolves via sdkExtensions`)
    const bail = ctx.listeners.get('sdk-extensions/resolve') ?? []
    assert.ok(bail.some(fn => typeof fn(method) === 'function'), `${method} resolves via bail channel`)
  }
  // WorkBuddy sign-in reaches the loopback route table even with no account
  // service and no WorkBuddy plugin installed: a clean plugin-not-installed,
  // never `unknown … SDK runtime method`.
  const started = await extensions.resolve('workbuddy/oauth/start')({ region: 'cn' })
  assert.deepEqual(started, { error: 'plugin-not-installed' })
  // Account methods fail with a clear message, not a missing-method error.
  await assert.rejects(() => extensions.resolve('account/state')({}), /account service is not available/)
  ctx.effects.forEach(fn => fn())
})

test('account state stream starts when deepseekAccount is present', async () => {
  const notified = []
  const account = {
    watch: async function* () { yield { status: 'signed-out', links: {}, attempt: null } },
    getState: async () => ({ status: 'signed-out', links: {}, attempt: null }),
  }
  const ctx = fakeCtx({ deepseekAccount: account })
  ctx.emit = (event, method, params) => notified.push([method, params])
  plugin.apply(ctx, {})
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.deepEqual(notified, [['account.changed', { view: { status: 'signed-out', links: { usageUrl: null, topUpUrl: null }, attempt: null } }]])
  const state = await ctx.provided.get('sdkExtensions').resolve('account/state')({})
  assert.equal(state.status, 'signed-out')
  ctx.effects.forEach(fn => fn())
})

const settleCatalog = async (resolve) => {
  for (let i = 0; i < 100; i++) {
    const out = resolve({})
    if (!out.refreshing) return out
    await new Promise(r => setTimeout(r, 5))
  }
  throw new Error('catalog refresh never settled')
}

test('deepseek/models: built-in first, background refresh publishes badge snapshot', async () => {
  let calls = 0
  const llm = {
    listModels: async (route) => {
      calls++
      // Account route lists models WITHOUT badges; official route carries the
      // snapshot badge. Both must merge, deduped by id.
      if (route === 'deepseek-account') return [
        { provider: route, id: 'deepseek-flash', name: 'DeepSeek-V4.1-Flash', description: 'desc' },
        { provider: route, id: 'deepseek-v4-pro', name: 'DeepSeek-V4-Pro' },
      ]
      return [
        { provider: route, id: 'deepseek-flash', name: 'DeepSeek-V4.1-Flash',
          badge: { text: { en: '1214' }, tone: 'info' } },
      ]
    },
  }
  const ctx = fakeCtx({ llm })
  plugin.apply(ctx, { catalogStage: 4 })
  const resolve = ctx.provided.get('sdkExtensions').resolve('deepseek/models')
  const first = resolve({})
  assert.equal(first.stage, 4)
  assert.deepEqual(first.models.map(m => m.id), ['deepseek-flash', 'deepseek-v4-pro'], 'built-in snapshot before any request settles')
  const out = await settleCatalog(resolve)
  assert.deepEqual(out.models, [
    { id: 'deepseek-flash', name: 'DeepSeek-V4.1-Flash', description: 'desc', badge: { label: '1214', tone: 'info' } },
    { id: 'deepseek-v4-pro', name: 'DeepSeek-V4-Pro' },
  ])
  assert.deepEqual(out.routes, [
    { route: 'deepseek-account', count: 2, badges: [] },
    { route: 'deepseek-official', count: 1, badges: ['1214'] },
  ])
  assert.ok(Object.isFrozen(out.models) && Object.isFrozen(out.models[0]) && Object.isFrozen(out.models[0].badge), 'snapshot is immutable')
  const callsAfter = calls
  resolve({}); resolve({ force: true })
  assert.equal(calls, callsAfter, 'fresh badge snapshot: no repeat request')
  ctx.effects.forEach(fn => fn())
})

test('catalog stage 1: route on, no catalog request', async () => {
  let calls = 0
  const llm = { listModels: async () => { calls++; return [] } }
  const ctx = fakeCtx({ llm })
  plugin.apply(ctx, { catalogStage: 1 })
  const resolve = ctx.provided.get('sdkExtensions').resolve('deepseek/models')
  const out = resolve({ force: true })
  assert.equal(out.stage, 1)
  assert.equal(out.refreshing, false)
  assert.deepEqual(out.models.map(m => m.id), ['deepseek-flash', 'deepseek-v4-pro'])
  assert.equal(calls, 0)
  ctx.effects.forEach(fn => fn())
})

test('catalog stage 2: request happens, snapshot not published', async () => {
  let calls = 0
  const llm = { listModels: async (route) => { calls++; return [{ provider: route, id: 'deepseek-flash', name: 'X', badge: { text: '1214', tone: 'info' } }] } }
  const ctx = fakeCtx({ llm })
  plugin.apply(ctx, { catalogStage: 2 })
  const resolve = ctx.provided.get('sdkExtensions').resolve('deepseek/models')
  resolve({ force: true })
  const out = await settleCatalog(resolve)
  assert.equal(calls, 2, 'both routes requested')
  assert.deepEqual(out.routes.map(r => r.count), [1, 1])
  assert.equal(out.models[0].badge, undefined, 'built-in snapshot untouched')
  assert.equal(out.loadedAt, 0)
  ctx.effects.forEach(fn => fn())
})

test('catalog single-flight + failure keeps old snapshot + 401 gate', async () => {
  let calls = 0
  let mode = 'ok'
  const llm = { listModels: async (route) => {
    calls++
    await new Promise(r => setTimeout(r, 10))
    if (mode === '401' && route === 'deepseek-account') {
      const e = new Error('unauthorized'); e.code = 'HTTP_401'; throw e
    }
    return [{ provider: route, id: 'deepseek-flash', name: 'DeepSeek-V4.1-Flash', badge: { text: '1214', tone: 'info' } }]
  } }
  const ctx = fakeCtx({ llm })
  plugin.apply(ctx, { catalogStage: 3 })
  const resolve = ctx.provided.get('sdkExtensions').resolve('deepseek/models')
  resolve({}); resolve({}); resolve({})
  const out = await settleCatalog(resolve)
  assert.equal(calls, 2, 'concurrent calls share one refresh')
  assert.equal(out.models[0].badge.label, '1214')
  mode = '401'
  // Force a stale refresh by disposing is not possible; use a fresh plugin
  // instance to check the 401 gate on its own.
  ctx.effects.forEach(fn => fn())
  calls = 0
  const ctx2 = fakeCtx({ llm })
  plugin.apply(ctx2, { catalogStage: 3 })
  const resolve2 = ctx2.provided.get('sdkExtensions').resolve('deepseek/models')
  resolve2({})
  const out2 = await settleCatalog(resolve2)
  assert.equal(out2.routes[0].error, 'HTTP_401')
  assert.equal(out2.models[0].badge.label, '1214', 'official success still publishes, old badge kept')
  const callsAfter401 = calls
  resolve2({}); resolve2({})
  await new Promise(r => setTimeout(r, 30))
  assert.equal(calls, callsAfter401, '401: no automatic retry')
  ctx2.effects.forEach(fn => fn())
})
