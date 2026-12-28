import assert from 'node:assert/strict'
import { beforeEach, test } from 'node:test'
import { createApp } from '../lib/app.js'
import { memoryStore } from '../lib/store.js'

let clock, store, app, dev, muse
const at = (s) => Date.parse(s)
const ORIGIN = 'https://x.test'

async function call(method, path, { key, cookie, body, form, headers = {} } = {}) {
  const res = await app(new Request(ORIGIN + path, {
    method,
    headers: { ...(key ? { authorization: `Bearer ${key}` } : {}), ...(cookie ? { cookie } : {}), ...(form ? { 'content-type': 'application/x-www-form-urlencoded' } : {}), ...headers },
    ...(body ? { body: JSON.stringify(body) } : form ? { body: new URLSearchParams(form).toString() } : {}),
  }))
  const text = await res.text()
  return { status: res.status, headers: res.headers, text, body: res.headers.get('content-type')?.includes('json') ? JSON.parse(text) : null }
}

const tx = (id, date, minor, extra = {}) => ({
  id, ts: at(date), merchant: 'MAX', location: 'DUBAI-AE', amount_minor: minor, currency: 'AED', aed_minor: minor, category_id: null, source: 'card', ...extra,
})
const snapshot = () => ({
  transactions: [
    tx('tx_a', '2026-12-24T00:00:00+04:00', 1_000_000, { category_id: 3 }),
    tx('tx_b', '2026-12-25T12:00:00+04:00', -2500),
    tx('tx_c', '2026-12-23T23:59:59+04:00', 7000, { merchant: 'NOON <script>alert(1)</script>' }),
    tx('tx_d', '2026-12-26T12:00:00+04:00', 36725, { merchant: 'OPENAI', amount_minor: 10000, currency: 'USD' }),
    ...Array.from({ length: 120 }, (_, i) => tx(`tx_old${i}`, '2026-10-10T12:00:00+04:00', 100, { merchant: `OLD ${i}` })),
  ],
  categories: [{ id: 3, name: 'Shopping', icon: '🛍️' }],
  settings: { budget_minor: 2_000_000, cycle_start_day: 24, rates: {} },
})

const newCode = async () => (await call('POST', '/device/dot-code', { key: dev })).body
const signIn = async (code) => call('POST', '/dashboard/login', { form: { code }, headers: { origin: ORIGIN } })
const cookieOf = (res) => res.headers.get('set-cookie').split(';')[0]

beforeEach(async () => {
  clock = at('2026-12-28T10:00:00+04:00')
  store = memoryStore()
  app = createApp({ store, pairingCode: 'ABCD-1234', secret: 's', now: () => clock })
  dev = (await call('POST', '/device/pair', { body: { code: 'ABCD-1234' } })).body.device_key
  await call('POST', '/device/sync', { key: dev, body: { snapshot: snapshot() } })
  muse = (await call('POST', '/device/muse-key', { key: dev })).body.key
})

test('no page shows data without a session', async () => {
  for (const [method, path] of [['GET', '/dashboard'], ['GET', '/dashboard?q=max&all=1'], ['HEAD', '/dashboard'], ['GET', '/dashboard/anything']]) {
    for (const options of [{}, { cookie: '__Host-adcb_dot=adcb_web_' + 'a'.repeat(48) + '_' + 'b'.repeat(12) }, { cookie: `__Host-adcb_dot=${muse}` }, { key: muse }, { key: dev }]) {
      const res = await call(method, path, options)
      assert([303, 405].includes(res.status), `${method} ${path} ${res.status}`)
      assert(!/OPENAI|MAX|AED/.test(res.text))
    }
  }
})

test('a code works once, expires, and the cookie is locked down', async () => {
  const { code, url } = await newCode()
  assert.match(code, /^[A-Z2-9]{4}-[A-Z2-9]{4}-[A-Z2-9]{4}$/)
  assert.equal(url, `${ORIGIN}/dashboard`)
  assert.equal((await signIn('AAAA-AAAA-AAAA')).status, 401)
  const ok = await signIn(code.toLowerCase().replaceAll('-', ' '))
  assert.deepEqual([ok.status, ok.headers.get('location')], [303, '/dashboard'])
  assert.match(ok.headers.get('set-cookie'), /^__Host-adcb_dot=adcb_web_\w+; Path=\/; Max-Age=15552000; HttpOnly; Secure; SameSite=Lax$/)
  assert.equal((await signIn(code)).status, 401)
  const second = (await newCode()).code
  clock += 10 * 60_000
  assert.equal((await signIn(second)).status, 401)
  const stored = JSON.stringify(await store.read())
  assert(!stored.includes(code.replaceAll('-', '')) && !stored.includes(cookieOf(ok).split('=')[1]))
})

test('the session cookie only reads the dashboard', async () => {
  const cookie = cookieOf(await signIn((await newCode()).code))
  const token = cookie.split('=')[1]
  assert.equal((await call('GET', '/v1/me', { key: token })).status, 401)
  assert.equal((await call('GET', '/v1/transactions', { cookie })).status, 401)
  assert.equal((await call('POST', '/v1/transactions', { key: token, body: { amount: 1, merchant: 'x' } })).status, 401)
  assert.equal((await call('POST', '/device/sync', { key: token, body: { snapshot: snapshot() } })).status, 401)
  const before = JSON.stringify(await store.read())
  for (const method of ['POST', 'PUT', 'PATCH', 'DELETE']) assert.equal((await call(method, '/dashboard', { cookie })).status, 405)
  await call('GET', '/dashboard?q=max&all=1', { cookie })
  assert.equal(JSON.stringify(await store.read()), before)
})

test('figures match the data and the API', async () => {
  const cookie = cookieOf(await signIn((await newCode()).code))
  const home = (await call('GET', '/dashboard', { cookie })).text
  const api = (await call('GET', '/v1/budget', { key: muse })).body
  assert.deepEqual([api.spent, api.remaining, api.safe_to_spend_per_day], [10342.25, 9657.75, 357.69])
  for (const s of ['AED 10,342.25', 'AED 9,657.75', 'AED 357.69', '27 days left', 'AED 20,000.00 budget', '2026-12-24 to 2027-01-23', 'USD 100.00', 'refund', 'AED -25.00', '2026-12-28 10:00']) assert(home.includes(s), s)
  assert(/Shopping<\/a><\/td><td class="r">1<\/td><td class="r">AED 10,000.00/.test(home))
  const past = (await call('GET', '/dashboard?cycle=1', { cookie })).text
  assert(past.includes('AED 70.00') && past.includes('Past cycle: 2026-11-24 to 2026-12-23'))
  const old = (await call('GET', '/dashboard?cycle=3', { cookie })).text
  assert(old.includes('AED 120.00') && old.includes('page 1 of 2'))
  assert((await call('GET', '/dashboard?cycle=3&page=2', { cookie })).text.includes('page 2 of 2'))
  const found = (await call('GET', '/dashboard?q=openai&all=1', { cookie })).text
  assert(found.includes('1 found · total AED 367.25'))
  assert((await call('GET', '/dashboard?category=Shopping', { cookie })).text.includes('1 found'))
})

test('merchant and search text cannot inject markup', async () => {
  const cookie = cookieOf(await signIn((await newCode()).code))
  const res = await call('GET', '/dashboard?all=1&q=' + encodeURIComponent('"><img src=x>'), { cookie })
  assert(!res.text.includes('<img'))
  const all = (await call('GET', '/dashboard?cycle=1', { cookie })).text
  assert(all.includes('&lt;script&gt;') && !all.includes('<script>'))
  assert.match(res.headers.get('content-security-policy'), /default-src 'none'/)
  assert.equal(res.headers.get('cache-control'), 'no-store')
})

test('revoking, signing out and expiry end access at once; Muse and the phone are unaffected', async () => {
  const one = cookieOf(await signIn((await newCode()).code))
  const two = cookieOf(await signIn((await newCode()).code))
  assert.equal((await call('POST', '/dashboard/logout', { cookie: one })).status, 303)
  assert.equal((await call('GET', '/dashboard', { cookie: one })).status, 303)
  assert.equal((await call('GET', '/dashboard', { cookie: two })).status, 200)
  const pending = (await newCode()).code
  const revoked = (await call('DELETE', '/device/dot', { key: dev })).body
  assert.equal(revoked.dot.sessions, 0)
  assert.equal((await call('GET', '/dashboard', { cookie: two })).status, 303)
  assert.equal((await signIn(pending)).status, 401)
  assert.equal((await call('GET', '/v1/me', { key: muse })).status, 200)
  const three = cookieOf(await signIn((await newCode()).code))
  clock += 181 * 86400_000
  assert.equal((await call('GET', '/dashboard', { cookie: three })).status, 303)
})

test('cross-site forms and code guessing are refused', async () => {
  const { code } = await newCode()
  assert.equal((await call('POST', '/dashboard/login', { form: { code }, headers: { origin: 'https://evil.test' } })).status, 403)
  assert.equal((await call('POST', '/dashboard/login', { form: { code }, headers: { 'sec-fetch-site': 'cross-site' } })).status, 403)
  let res
  for (let i = 0; i < 6; i++) res = await signIn('AAAA-AAAA-AAAA')
  assert.equal(res.status, 429)
})

test('last sync time moves on unchanged data, but not on every call', async () => {
  const sync = () => call('POST', '/device/sync', { key: dev, body: { snapshot: snapshot() } })
  const first = (await store.read()).synced_at
  clock += 5 * 60_000
  await sync()
  assert.equal((await store.read()).synced_at, first)
  clock += 5 * 60_000
  await sync()
  assert.equal((await store.read()).synced_at, '2026-12-28T10:10:00+04:00')
})
