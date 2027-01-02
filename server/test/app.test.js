import assert from 'node:assert/strict'
import { beforeEach, test } from 'node:test'
import { createApp, txId } from '../lib/app.js'
import { memoryStore } from '../lib/store.js'

let clock, store, app, dev, muse
const at = (s) => Date.parse(s)

async function call(method, path, { key, body, headers = {} } = {}) {
  const res = await app(new Request('https://x.test' + path, {
    method, headers: { ...(key ? { authorization: `Bearer ${key}` } : {}), ...headers }, ...(body ? { body: JSON.stringify(body) } : {}),
  }))
  return { status: res.status, headers: res.headers, body: await res.json() }
}

const tx = (id, date, aed, extra = {}) => ({
  id, ts: at(date), merchant: 'MAX', location: 'DUBAI-AE', amount_minor: aed, currency: 'AED', aed_minor: aed, category_id: null, source: 'card', ...extra,
})
const snapshot = () => ({
  transactions: [
    tx('tx_a', '2026-12-24T00:00:00+04:00', 10000, { category_id: 3 }),
    tx('tx_b', '2026-12-25T12:00:00+04:00', -2500),
    tx('tx_c', '2026-12-23T23:59:59+04:00', 7000, { merchant: 'NOON' }),
    tx('tx_d', '2026-12-26T12:00:00+04:00', 36725, { merchant: 'OPENAI', amount_minor: 10000, currency: 'USD' }),
  ],
  categories: [{ id: 3, name: 'Shopping', icon: '🛍️' }, { id: 5, name: 'Groceries', icon: '🛒' }],
  settings: { budget_minor: 1000000, cycle_start_day: 24, rates: { USD: 3.6725 } },
})

beforeEach(async () => {
  clock = at('2026-12-28T10:00:00+04:00')
  store = memoryStore()
  app = createApp({ store, pairingCode: 'ABCD-1234', secret: 's', now: () => clock })
  dev = (await call('POST', '/device/pair', { body: { code: 'abcd-1234' } })).body.device_key
  await call('POST', '/device/sync', { key: dev, body: { snapshot: snapshot() } })
  muse = (await call('POST', '/device/muse-key', { key: dev })).body.key
})

test('keys: wrong, forged, swapped and revoked keys are refused; only hashes are stored', async () => {
  assert.equal((await call('POST', '/device/pair', { body: { code: 'nope' } })).status, 401)
  for (const key of [undefined, 'x', 'adcb_muse_' + 'a'.repeat(48) + '_' + 'b'.repeat(12), dev]) assert.equal((await call('GET', '/v1/me', { key })).status, 401)
  assert.equal((await call('POST', '/device/sync', { key: muse, body: { snapshot: snapshot() } })).status, 401)
  assert.equal((await call('GET', '/v1/me', { headers: { 'x-api-key': muse } })).status, 200)
  const stored = JSON.stringify(await store.read())
  assert(!stored.includes(muse) && !stored.includes(dev))
  await call('DELETE', '/device/muse-key', { key: dev })
  assert.equal((await call('GET', '/v1/me', { key: muse })).status, 401)
})

test('a new Muse key replaces the old one, a new phone the old phone', async () => {
  const next = (await call('POST', '/device/muse-key', { key: dev })).body.key
  assert.equal((await call('GET', '/v1/me', { key: muse })).status, 401)
  assert.equal((await call('GET', '/v1/me', { key: next })).status, 200)
  await call('POST', '/device/pair', { body: { code: 'ABCD-1234' } })
  assert.equal((await call('POST', '/device/sync', { key: dev, body: { snapshot: snapshot() } })).status, 401)
  assert.equal((await store.read()).snapshot, undefined)
  assert.equal((await call('GET', '/v1/me', { key: next })).status, 401)
})

test('fields that must stay on the phone are dropped even if sent', async () => {
  const s = snapshot()
  Object.assign(s.transactions[0], { rawText: 'SECRET SMS', cardId: 'XX1332', avlCreditLimitMinor: 5 })
  await call('POST', '/device/sync', { key: dev, body: { snapshot: s } })
  const stored = JSON.stringify(await store.read())
  assert(!/SECRET|1332|avlCredit/.test(stored))
})

test('lists newest first with cursors and filters', async () => {
  const p1 = (await call('GET', '/v1/transactions?limit=3', { key: muse })).body
  assert.deepEqual(p1.data.map((t) => t.id), ['tx_d', 'tx_b', 'tx_a'])
  const p2 = (await call('GET', `/v1/transactions?limit=3&cursor=${p1.next_cursor}`, { key: muse })).body
  assert.deepEqual([p2.data.map((t) => t.id), p2.next_cursor], [['tx_c'], null])
  assert.deepEqual(p1.data[0], {
    id: 'tx_d', date: '2026-12-26T12:00:00+04:00', type: 'purchase', merchant: 'OPENAI', location: 'DUBAI-AE', amount: 100, currency: 'USD',
    amount_aed: 367.25, category: null, source: 'card', sync_status: 'synced',
  })
  const ids = async (q) => (await call('GET', '/v1/transactions?' + q, { key: muse })).body.data.map((t) => t.id)
  assert.deepEqual(await ids('q=noon'), ['tx_c'])
  assert.deepEqual(await ids('category_id=3'), ['tx_a'])
  assert.deepEqual(await ids('from=2026-12-24&to=2026-12-26'), ['tx_b', 'tx_a'])
  assert.equal((await call('GET', '/v1/transactions?limit=0', { key: muse })).status, 400)
  assert.equal((await call('GET', '/v1/transactions?cursor=zzz', { key: muse })).status, 400)
})

test('summary and budget follow the billing cycle and subtract refunds', async () => {
  const s = (await call('GET', '/v1/summary', { key: muse })).body
  assert.deepEqual([s.from, s.to, s.total, s.transaction_count], ['2026-12-24T00:00:00+04:00', '2027-01-24T00:00:00+04:00', 442.25, 3])
  assert.equal((await call('GET', '/v1/summary?cycles_ago=1', { key: muse })).body.total, 70)
  const b = (await call('GET', '/v1/budget', { key: muse })).body
  assert.deepEqual([b.spent, b.remaining, b.cycle.days_left_including_today], [442.25, 9557.75, 27])
  assert.deepEqual(b.not_counted_categories, [])
})

test('categories with their own budget are left out of the budget, not out of the spending', async () => {
  const s = snapshot()
  s.settings.separate_category_ids = [3]
  await call('POST', '/device/sync', { key: dev, body: { snapshot: s } })
  const b = (await call('GET', '/v1/budget', { key: muse })).body
  assert.deepEqual([b.spent, b.remaining, b.not_counted_categories], [342.25, 9657.75, ['Shopping']])
  assert.equal((await call('GET', '/v1/summary', { key: muse })).body.total, 442.25)
  s.settings.separate_category_ids = ['x']
  assert.equal((await call('POST', '/device/sync', { key: dev, body: { snapshot: s } })).status, 400)
})

test('writes show immediately, then reach the phone once', async () => {
  const headers = { 'idempotency-key': 'k1' }
  const add = { amount: 20, merchant: 'Taxi', currency: 'USD', category_id: 5, date: '2026-12-27T08:00:00+04:00' }
  const created = await call('POST', '/v1/transactions', { key: muse, body: add, headers })
  assert.deepEqual([created.status, created.body.amount_aed, created.body.sync_status], [201, 73.45, 'pending'])
  assert.equal((await call('POST', '/v1/transactions', { key: muse, body: add, headers })).body.id, created.body.id)
  assert.equal((await call('POST', '/v1/transactions', { key: muse, body: { ...add, amount: 21 }, headers })).status, 409)

  const patched = await call('PATCH', '/v1/transactions/tx_b', { key: muse, body: { category_id: 5, apply_to_merchant: true } })
  assert.equal(patched.body.category.name, 'Groceries')
  assert.equal((await call('GET', '/v1/transactions/tx_a', { key: muse })).body.category.id, 5)
  assert.equal((await call('PATCH', '/v1/budget', { key: muse, body: { budget: 500 } })).body.budget, 500)

  const { pending } = (await call('POST', '/device/sync', { key: dev, body: { snapshot: snapshot() } })).body
  assert.deepEqual(pending.map((c) => c.type), ['add_transaction', 'set_category', 'set_budget'])
  assert.equal(pending[0].tx.id, txId(`muse_${pending[0].id}`))
  const after = snapshot()
  after.transactions.push({ ...pending[0].tx })
  const done = await call('POST', '/device/sync', { key: dev, body: { snapshot: after, applied: pending.map((c) => c.id) } })
  assert.deepEqual(done.body.pending, [])
  // A retry after the phone took it still finds the same transaction.
  assert.equal((await call('POST', '/v1/transactions', { key: muse, body: add, headers })).body.sync_status, 'synced')
  assert.deepEqual(done.body.activity.map((a) => a.action).slice(0, 2), ['PATCH /v1/budget', 'GET /v1/transactions/{id}'])
})

test('bad writes and deletes are refused', async () => {
  for (const body of [{ amount: -1, merchant: 'x' }, { amount: 0, merchant: 'x' }, { amount: '5', merchant: 'x' }, { amount: 5 }, { amount: 5, merchant: 'x', currency: 'ZZZ' },
    { amount: 5, merchant: 'x', category_id: 99 }, { amount: 5, merchant: 'x', date: 'tomorrow' }, { amount: 5, merchant: 'x', date: '2027-02-01' }]) {
    assert.equal((await call('POST', '/v1/transactions', { key: muse, body })).status, 400, JSON.stringify(body))
  }
  assert.equal((await call('PATCH', '/v1/transactions/tx_a', { key: muse, body: { amount: 1, category_id: 3 } })).status, 400)
  assert.equal((await call('PATCH', '/v1/transactions/tx_zz', { key: muse, body: { category_id: 3 } })).status, 404)
  const del = await call('DELETE', '/v1/transactions/tx_a', { key: muse })
  assert.deepEqual([del.status, del.headers.get('allow')], [405, 'GET, PATCH'])
  assert.equal((await store.read()).pending?.length ?? 0, 0)
})

test('limits requests and pairing guesses', async () => {
  let r
  for (let i = 0; i < 61; i++) r = await call('GET', '/v1/me', { key: muse })
  assert.equal(r.status, 429)
  assert(Number(r.headers.get('retry-after')) > 0)
  clock += 60_000
  assert.equal((await call('GET', '/v1/me', { key: muse })).status, 200)
  for (let i = 0; i < 6; i++) r = await call('POST', '/device/pair', { body: { code: 'guess' } })
  assert.equal(r.status, 429)
})

test('turning it off deletes everything', async () => {
  assert.equal((await call('DELETE', '/device', { key: dev })).status, 200)
  assert.equal(await store.read(), null)
  assert.equal((await call('GET', '/v1/me', { key: muse })).status, 401)
})

test('unchanged syncs do not write', async () => {
  let writes = 0
  const update = store.update
  store.update = (fn) => update(async (s) => { const n = await fn(s); if (n !== undefined) writes++; return n })
  await call('POST', '/device/sync', { key: dev, body: { snapshot: snapshot() } })
  assert.equal(writes, 0)
})

test('openapi is public and complete', async () => {
  const doc = (await call('GET', '/openapi.json')).body
  assert.equal(doc.servers[0].url, 'https://x.test')
  assert.deepEqual(Object.keys(doc.paths), ['/v1/me', '/v1/transactions', '/v1/transactions/{id}', '/v1/categories', '/v1/budget', '/v1/summary'])
})
