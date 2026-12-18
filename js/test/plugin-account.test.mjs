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

test('deepseek/models returns the listing badge (snapshot) and description', async () => {
  const llm = {
    listModels: async (route) => {
      // Account route lists models WITHOUT badges; official route carries the
      // snapshot badge nested in client_metadata. Both must merge.
      if (route === 'deepseek-account') return [
        { provider: route, id: 'deepseek-flash', name: 'DeepSeek-V4.1-Flash', description: 'desc' },
        { provider: route, id: 'deepseek-v4-pro', name: 'DeepSeek-V4-Pro' },
      ]
      return [
        // Real engine 0.3 shape: listing decode already extracted
        // client_metadata["deepseek-harness"].badge into LlmModelInfo.badge.
        { provider: route, id: 'deepseek-flash', name: 'DeepSeek-V4.1-Flash',
          badge: { text: { en: '1214' }, tone: 'info' } },
      ]
    },
  }
  const ctx = fakeCtx({ llm })
  plugin.apply(ctx, { catalogStage: 4 })
  const out = await ctx.provided.get('sdkExtensions').resolve('deepseek/models')({})
  assert.deepEqual(out, { models: [
    { id: 'deepseek-flash', name: 'DeepSeek-V4.1-Flash', description: 'desc', badge: { label: '1214', tone: 'info' } },
    { id: 'deepseek-v4-pro', name: 'DeepSeek-V4-Pro' },
  ], routes: [
    { route: 'deepseek-account', count: 2, badges: [] },
    { route: 'deepseek-official', count: 1, badges: ['1214'] },
  ] })
  ctx.effects.forEach(fn => fn())
})
