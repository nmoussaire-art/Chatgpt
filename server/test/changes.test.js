import assert from 'node:assert/strict'
import { beforeEach, test } from 'node:test'
import { createApp } from '../lib/app.js'
import { memoryStore } from '../lib/store.js'

let clock, store, app, dev, muse, cookie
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
const tx = (id, date, merchant, minor, category_id = null) => ({
  id, ts: at(date), merchant, location: 'DUBAI-AE', amount_minor: minor, currency: 'AED', aed_minor: minor, category_id, source: 'card',
})
const snapshot = () => ({
  transactions: [
    tx('tx_a', '2026-12-27T10:00:00+04:00', 'MAX', 1000), tx('tx_b', '2026-12-26T10:00:00+04:00', 'max ', 2000, 3),
    tx('tx_c', '2026-10-10T10:00:00+04:00', 'MAX', 3000), tx('tx_d', '2026-12-25T10:00:00+04:00', 'NOON', 4000),
  ],
  categories: [{ id: 3, name: 'Shopping', icon: '🛍️' }, { id: 5, name: 'Groceries', icon: '🛒' }],
  settings: { budget_minor: 100_000, cycle_start_day: 24, rates: { USD: 3.6725 } },
})
const sync = (extra = {}, snap = snapshot()) => call('POST', '/device/sync', { key: dev, body: { snapshot: snap, ...extra } })
const tokenIn = (res) => /name="token" value="([^"]+)"/.exec(res.text)?.[1]
const preview = (form, c = cookie) => call('POST', '/dashboard/preview', { cookie: c, form, headers: { origin: ORIGIN } })
const confirm = (token, extra = {}, c = cookie) => call('POST', '/dashboard/confirm', { cookie: c, form: { token, ...extra }, headers: { origin: ORIGIN } })
const change = async (form) => {
  const p = await preview(form)
  assert.equal(p.status, 200, p.text)
  return confirm(tokenIn(p))
}
const pending = async () => (await store.read()).pending ?? []
const signIn = async () => {
  const { code } = (await call('POST', '/device/dot-code', { key: dev })).body
  return (await call('POST', '/dashboard/login', { form: { code } })).headers.get('set-cookie').split(';')[0]
}
const allow = () => call('POST', '/device/dot-write', { key: dev })

beforeEach(async () => {
  clock = at('2026-12-28T10:00:00+04:00')
  store = memoryStore()
  app = createApp({ store, pairingCode: 'ABCD-1234', secret: 's', now: () => clock })
  dev = (await call('POST', '/device/pair', { body: { code: 'ABCD-1234' } })).body.device_key
  await sync()
  muse = (await call('POST', '/device/muse-key', { key: dev })).body.key
  cookie = await signIn()
})

test('read-only by default: no forms, and every change route refuses', async () => {
  const home = (await call('GET', '/dashboard', { cookie })).text
  assert(home.includes('Allow Dot to make changes'))
  assert(home.includes('View only') && !home.includes('/dashboard/edit') && !home.includes('/dashboard/manage'))
  for (const path of ['/dashboard/manage', '/dashboard/edit?tx=tx_a']) assert.equal((await call('GET', path, { cookie })).status, 403)
  assert.equal((await preview({ op: 'budget', amount: '5' })).status, 403)
  assert.equal((await confirm('x.y')).status, 403)
  assert.equal((await call('POST', '/device/dot-write', { cookie })).status, 401)
  assert.equal((await call('POST', '/device/dot-write', { key: muse })).status, 401)
  assert.equal((await pending()).length, 0)
})

test('turning on write keeps the sign-in, and survives a new sign-in', async () => {
  assert.equal((await allow()).body.dot.write, true)
  const on = (await call('GET', '/dashboard', { cookie })).text
  assert(on.includes('Changes are allowed') && !on.includes('Allow Dot to make changes'))
  cookie = await signIn()
  assert((await call('GET', '/dashboard/manage', { cookie })).text.includes('Add a manual expense'))
})

test('a preview saves nothing; confirming saves once', async () => {
  await allow()
  const before = JSON.stringify(await store.read())
  const p = await preview({ op: 'budget', amount: '1500' })
  assert(p.text.includes('from AED 1,000.00 to AED 1,500.00'))
  assert.equal(JSON.stringify(await store.read()), before)
  assert.equal((await confirm(tokenIn(p))).status, 200)
  const again = await confirm(tokenIn(p))
  assert.deepEqual([again.status, again.headers.get('location')], [303, '/dashboard/history'])
  assert.deepEqual((await pending()).map((c) => [c.type, c.budget_minor, c.from, c.by]), [['set_budget', 150000, 100000, 'dot']])
  assert((await call('GET', '/dashboard', { cookie })).text.includes('AED 1,500.00 budget'))
})

test('one transaction, or the whole merchant with a full preview', async () => {
  await allow()
  const one = await preview({ op: 'category', tx: 'tx_a', category: '5', scope: 'one' })
  assert(one.text.includes('1 transaction(s) will change'))
  const all = await preview({ op: 'category', tx: 'tx_a', category: '3', scope: 'merchant', future: '1' })
  assert(all.text.includes('2 transaction(s) will change') && all.text.includes('2026-10-10') && all.text.includes('Future transactions') && !all.text.includes('NOON'))
  await confirm(tokenIn(all))
  const [c] = await pending()
  assert.deepEqual([c.type, c.items.map((i) => i.tx_id), c.category_id, c.remember], ['set_categories', ['tx_a', 'tx_c'], 3, true])
  const rows = (await call('GET', '/v1/transactions?category_id=3', { key: muse })).body.data
  assert.deepEqual(rows.map((t) => t.id), ['tx_a', 'tx_b', 'tx_c'])
})

test('data that changed after the preview must be confirmed again', async () => {
  await allow()
  const p = await preview({ op: 'category', tx: 'tx_a', category: '5', scope: 'merchant' })
  const snap = snapshot()
  snap.transactions.push(tx('tx_new', '2026-12-28T09:00:00+04:00', 'MAX', 500))
  await sync({}, snap)
  const stale = await confirm(tokenIn(p))
  assert(stale.text.includes('The data changed after your preview') && stale.text.includes('4 transaction(s)'))
  assert.equal((await pending()).length, 0)
  await confirm(tokenIn(stale))
  assert.equal((await pending())[0].items.length, 4)
})

test('categories: create, use before the phone has it, rename', async () => {
  await allow()
  await change({ op: 'new_category', name: ' Kids  ', icon: '🧸' })
  const id = (await pending())[0].category.id
  await change({ op: 'category', tx: 'tx_d', category: String(id), scope: 'one' })
  await change({ op: 'rename', category: String(id), name: 'Children' })
  const home = (await call('GET', '/dashboard', { cookie })).text
  assert(home.includes('Children'))
  for (const form of [{ op: 'new_category', name: 'shopping' }, { op: 'new_category', name: '' }, { op: 'rename', category: '5', name: 'Children' },
    { op: 'rename', category: '999', name: 'x' }, { op: 'category', tx: 'tx_zz', category: '3' }, { op: 'category', tx: 'tx_a', category: '999' },
    { op: 'budget', amount: '-4' }, { op: 'expense', merchant: 'x', amount: '0' }, { op: 'expense', merchant: 'x', amount: '5', date: '2027-01-30' }, { op: 'delete', tx: 'tx_a' }]) {
    assert.equal((await preview(form)).status, 400, JSON.stringify(form))
  }
  assert.equal((await pending()).length, 3)
})

test('manual expenses warn about duplicates', async () => {
  await allow()
  const form = { op: 'expense', merchant: 'Taxi', amount: '20', currency: 'USD', date: '2026-12-27', category: '3' }
  await change(form)
  const dup = await preview(form)
  assert(dup.text.includes('looks like a duplicate'))
  assert((await confirm(tokenIn(dup))).text.includes('Add it anyway'))
  assert.equal((await pending()).length, 1)
  await confirm(tokenIn(dup), { anyway: '1' })
  const list = await pending()
  assert.equal(list.length, 2)
  assert.notEqual(list[0].tx.id, list[1].tx.id)
  assert.equal(list[0].tx.aed_minor, 7345)
})

test('confirmations cannot be forged, reused elsewhere or used late', async () => {
  await allow()
  const token = tokenIn(await preview({ op: 'budget', amount: '7' }))
  const [body, mac] = token.split('.')
  const other = Buffer.from(JSON.stringify({ ...JSON.parse(Buffer.from(body, 'base64url')), spec: { op: 'budget', amount: '9', nonce: 'n' } })).toString('base64url')
  assert.equal((await confirm(`${other}.${mac}`)).status, 400)
  const second = await signIn()
  assert.equal((await confirm(token, {}, second)).status, 400)
  assert.equal((await call('POST', '/dashboard/confirm', { cookie, form: { token }, headers: { origin: 'https://evil.test' } })).status, 403)
  clock += 11 * 60_000
  assert.equal((await confirm(token)).status, 400)
  assert.equal((await pending()).length, 0)
})

test('turning write off or revoking cancels what the phone has not taken, and Muse is unaffected', async () => {
  await allow()
  await call('PATCH', '/v1/budget', { key: muse, body: { budget: 10 } })
  await change({ op: 'new_category', name: 'Temp' })
  const token = tokenIn(await preview({ op: 'budget', amount: '7' }))
  await call('DELETE', '/device/dot-write', { key: dev })
  assert.equal((await confirm(token)).status, 403)
  assert.deepEqual((await pending()).map((c) => c.type), ['set_budget'])
  const history = (await call('GET', '/dashboard/history', { cookie })).text
  assert(history.includes('cancelled') && history.includes('muse') && history.includes('waiting for phone'))
  await call('DELETE', '/device/dot', { key: dev })
  assert.equal((await call('GET', '/dashboard/history', { cookie })).status, 303)
  assert.equal((await call('GET', '/v1/me', { key: muse })).status, 200)
})

test('history shows what the phone applied or skipped; a new phone starts without it', async () => {
  await allow()
  await change({ op: 'budget', amount: '7' })
  await change({ op: 'category', tx: 'tx_a', category: '5', scope: 'merchant' })
  const [a, b] = await pending()
  const done = await sync({ applied: [a.id, b.id], conflicts: [{ id: b.id, skipped: 1, total: 3 }] })
  assert.deepEqual(done.body.dot.changes.map((h) => h.status), ['applied, 1 skipped: changed on the phone', 'applied'])
  await call('POST', '/device/pair', { body: { code: 'ABCD-1234' } })
  assert.equal((await store.read()).history, undefined)
})
