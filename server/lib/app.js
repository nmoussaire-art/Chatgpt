import { createHash, createHmac, randomBytes, timingSafeEqual } from 'node:crypto'
import { CODE_LIFETIME_MS, createDashboard, newDotCode } from './dashboard.js'
import { openapi } from './openapi.js'

const UAE_OFFSET_MS = 4 * 3600_000
const DAY_MS = 86400_000
const LIMIT_PER_MINUTE = 60
const PAIR_ATTEMPTS_PER_MINUTE = 5
const MAX_BODY_BYTES = 4_000_000
const AUDIT_ENTRIES = 300
const READ_AUDIT_INTERVAL_MS = 3600_000
/** Unchanged syncs move "last synced" forward at most this often, to save storage writes. */
const SYNC_TIME_STEP_MS = 10 * 60_000

class ApiError extends Error {
  constructor(status, code, message, headers = {}) {
    super(message)
    Object.assign(this, { status, code, headers })
  }
}
const bad = (message) => new ApiError(400, 'invalid_request', message)
const notFound = () => new ApiError(404, 'not_found', 'No such resource.')

const sha256 = (s) => createHash('sha256').update(s).digest('hex')
const sameText = (a, b) => timingSafeEqual(Buffer.from(sha256(a)), Buffer.from(sha256(b)))
const reply = (status, body, headers = {}) =>
  new Response(body === null ? null : JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store', ...headers },
  })

const isoUae = (ms) => new Date(ms + UAE_OFFSET_MS).toISOString().replace(/(\.\d+)?Z$/, '+04:00')
const uaeDate = (ms) => new Date(ms + UAE_OFFSET_MS).toISOString().slice(0, 10)
const money = (minor) => (minor == null ? null : minor / 100)

/** The phone derives the same id from its own key for the row, so it is stable across syncs. */
export const txId = (dedupeKey) => 'tx_' + sha256(dedupeKey).slice(0, 20)

export function createApp({ store, pairingCode, secret, now = Date.now }) {
  if (!secret || !pairingCode) throw new Error('KEY_SECRET and PAIRING_CODE must be set')

  // ---- Keys. The checksum lets forged keys be refused without touching storage.
  const checksum = (s) => createHmac('sha256', secret).update(s).digest('hex').slice(0, 12)
  const newKey = (kind) => {
    const body = `adcb_${kind}_${randomBytes(24).toString('hex')}`
    return `${body}_${checksum(body)}`
  }
  const wellFormed = (key, kind) => {
    const i = key.lastIndexOf('_')
    return key.startsWith(`adcb_${kind}_`) && sameText(key.slice(i + 1), checksum(key.slice(0, i)))
  }

  // ---- Rate limit, per server instance.
  const windows = new Map()
  function limit(id, max) {
    const t = now()
    const w = windows.get(id)
    if (!w || t - w.start >= 60_000) {
      if (windows.size > 1000) windows.clear()
      windows.set(id, { start: t, count: 1 })
    } else if (++w.count > max) {
      const retry = Math.ceil((w.start + 60_000 - t) / 1000)
      throw new ApiError(429, 'rate_limited', `At most ${max} requests per minute.`, { 'retry-after': String(retry) })
    }
  }

  async function authenticate(req, kind) {
    const header = req.headers.get('authorization') ?? ''
    const key = (/^Bearer\s+(\S+)$/i.exec(header)?.[1] ?? req.headers.get('x-api-key') ?? '').trim()
    const denied = new ApiError(401, 'unauthorized', 'Missing, invalid or revoked API key.', { 'www-authenticate': 'Bearer' })
    if (!key || !wellFormed(key, kind)) throw denied
    const hash = sha256(key)
    limit(hash, LIMIT_PER_MINUTE)
    const state = await store.read()
    const expected = kind === 'dev' ? state?.device_key_hash : state?.muse_key?.hash
    if (!expected || !sameText(expected, hash)) throw denied
    return { state, hash }
  }
  /** Re-checked inside every write: the key may have been revoked since [authenticate]. */
  const requireMuse = (state, hash) => {
    if (state?.muse_key?.hash !== hash) throw new ApiError(401, 'unauthorized', 'This API key was revoked.')
  }

  async function body(req) {
    const text = await req.text()
    if (text.length > MAX_BODY_BYTES) throw new ApiError(413, 'too_large', 'Request body is too large.')
    let value
    try { value = JSON.parse(text || '{}') } catch { throw bad('The body is not valid JSON.') }
    if (typeof value !== 'object' || value === null || Array.isArray(value)) throw bad('The body must be a JSON object.')
    return value
  }

  const audit = (state, who, action, detail) => {
    state.audit = [{ at: isoUae(now()), key: who, action, ...(detail ? { detail } : {}) }, ...(state.audit ?? [])].slice(0, AUDIT_ENTRIES)
  }

  /** Change history shown on the dashboard. Unlike the audit log it is dropped when another phone pairs. */
  const record = (state, id, by, summary) => {
    state.history = [{ id, at: isoUae(now()), by, summary, status: 'waiting for phone' }, ...(state.history ?? [])].slice(0, 300)
  }
  /** Cancels Dot's changes that haven't reached the phone, when the phone withdraws its permission. */
  const cancelDot = (state) => {
    const cancelled = new Set((state.pending ?? []).filter((c) => c.by === 'dot').map((c) => c.id))
    return {
      pending: (state.pending ?? []).filter((c) => !cancelled.has(c.id)),
      history: (state.history ?? []).map((h) => (cancelled.has(h.id) ? { ...h, status: 'cancelled' } : h)),
    }
  }

  // ---- What Muse sees: the phone's snapshot with not-yet-applied changes on top.
  function view(state) {
    const s = state.snapshot ?? { transactions: [], categories: [], settings: {} }
    const txs = new Map(s.transactions.map((t) => [t.id, { ...t, pending: false }]))
    let budget = s.settings.budget_minor ?? 0
    const categories = new Map(s.categories.map((c) => [c.id, c]))
    for (const c of state.pending ?? []) {
      if (c.type === 'add_transaction') {
        if (!txs.has(c.tx.id)) txs.set(c.tx.id, { ...c.tx, pending: true })
      } else if (c.type === 'set_category') {
        const target = txs.get(c.tx_id)
        if (!target) continue
        const merchant = target.merchant?.trim().toLowerCase()
        for (const t of c.apply_to_merchant && merchant ? txs.values() : [target]) {
          if (t === target || t.merchant?.trim().toLowerCase() === merchant) Object.assign(t, { category_id: c.category_id, pending: true })
        }
      } else if (c.type === 'set_categories') {
        for (const { tx_id: id } of c.items) {
          if (txs.has(id)) Object.assign(txs.get(id), { category_id: c.category_id, pending: true })
        }
      } else if (c.type === 'create_category') categories.set(c.category.id, c.category)
      else if (c.type === 'rename_category') {
        if (categories.has(c.category_id)) categories.set(c.category_id, { ...categories.get(c.category_id), name: c.name })
      } else if (c.type === 'set_budget') budget = c.budget_minor
    }
    return {
      txs: [...txs.values()].sort((a, b) => b.ts - a.ts || (a.id < b.id ? 1 : -1)),
      categories, budget, cycleDay: s.settings.cycle_start_day ?? 1, rates: s.settings.rates ?? {},
      separate: new Set(s.settings.separate_category_ids ?? []),
    }
  }

  const present = (t, categories) => ({
    id: t.id,
    date: isoUae(t.ts),
    type: t.amount_minor < 0 ? 'refund' : 'purchase',
    merchant: t.merchant,
    location: t.location,
    amount: money(t.amount_minor),
    currency: t.currency,
    amount_aed: money(t.aed_minor),
    category: categories.has(t.category_id) ? { id: t.category_id, name: categories.get(t.category_id).name } : null,
    source: t.source,
    sync_status: t.pending ? 'pending' : 'synced',
  })

  const cycleStartOf = (year, month, day) => Date.UTC(year, month, day) - UAE_OFFSET_MS
  function cycle(startDay, ago) {
    const today = new Date(now() + UAE_OFFSET_MS)
    const month = today.getUTCMonth() - (today.getUTCDate() < startDay ? 1 : 0) - ago
    return { start: cycleStartOf(today.getUTCFullYear(), month, startDay), end: cycleStartOf(today.getUTCFullYear(), month + 1, startDay) }
  }

  // ---- Input checks
  const int = (value, name, { min, max, fallback }) => {
    if (value === null || value === undefined || value === '') return fallback
    const n = Number(value)
    if (!Number.isInteger(n) || n < min || n > max) throw bad(`"${name}" must be a whole number from ${min} to ${max}.`)
    return n
  }
  const amountMinor = (value, name) => {
    const minor = typeof value === 'number' ? Math.round(value * 100) : NaN
    if (!Number.isFinite(minor) || minor < 0 || minor > 1e11) throw bad(`"${name}" must be a number of at least 0.`)
    return minor
  }
  const time = (value, name) => {
    if (/^\d{4}-\d{2}-\d{2}$/.test(value)) value += 'T00:00:00+04:00'
    if (typeof value !== 'string' || !/T.*(Z|[+-]\d{2}:?\d{2})$/.test(value) || Number.isNaN(Date.parse(value))) {
      throw bad(`"${name}" must be a date (2026-12-28) or an ISO 8601 time with a time zone.`)
    }
    return Date.parse(value)
  }
  const categoryId = (value, categories) => {
    if (value === null) return null
    if (!categories.has(value)) throw bad('"category_id" is not one of the ids from GET /v1/categories.')
    return value
  }

  // ---- Muse endpoints
  const museRoutes = [
    ['GET', /^\/v1\/me$/, ({ state }) => ({
      user: { id: 'me', name: 'Owner of this ADCB Tracker app' },
      app: 'ADCB Tracker',
      scopes: ['read', 'write'],
      last_synced_at: state.synced_at ?? null,
      transaction_count: state.snapshot?.transactions.length ?? 0,
      pending_changes: state.pending?.length ?? 0,
    })],

    ['GET', /^\/v1\/transactions$/, ({ v, query }) => {
      const max = int(query.get('limit'), 'limit', { min: 1, max: 200, fallback: 50 })
      const from = query.get('from') ? time(query.get('from'), 'from') : -Infinity
      const to = query.get('to') ? time(query.get('to'), 'to') : Infinity
      const text = query.get('q')?.trim().toLowerCase()
      const category = query.get('category_id')
      let rows = v.txs.filter((t) => t.ts >= from && t.ts < to &&
        (!text || `${t.merchant ?? ''} ${t.location ?? ''}`.toLowerCase().includes(text)) &&
        (!category || (category === 'none' ? !v.categories.has(t.category_id) : String(t.category_id) === category)))
      const cursor = query.get('cursor')
      if (cursor) {
        const [ts, id] = Buffer.from(cursor, 'base64url').toString().split('|')
        if (!id || !Number.isFinite(Number(ts))) throw bad('"cursor" is not valid; use next_cursor from the previous page.')
        rows = rows.filter((t) => t.ts < Number(ts) || (t.ts === Number(ts) && t.id < id))
      }
      const page = rows.slice(0, max)
      const last = page.at(-1)
      return {
        data: page.map((t) => present(t, v.categories)),
        next_cursor: rows.length > max ? Buffer.from(`${last.ts}|${last.id}`).toString('base64url') : null,
      }
    }],

    ['GET', /^\/v1\/transactions\/([\w-]+)$/, ({ v, params }) => {
      const t = v.txs.find((x) => x.id === params[0])
      if (!t) throw notFound()
      return present(t, v.categories)
    }],

    ['GET', /^\/v1\/categories$/, ({ v }) => ({ data: [...v.categories.values()].map(({ id, name, icon }) => ({ id, name, icon })) })],

    ['GET', /^\/v1\/budget$/, ({ v }) => budgetView(v)],

    ['GET', /^\/v1\/summary$/, ({ v, query }) => {
      const custom = query.get('from') || query.get('to')
      let range
      if (custom) {
        if (!query.get('from') || !query.get('to')) throw bad('Send both "from" and "to", or neither.')
        range = { start: time(query.get('from'), 'from'), end: time(query.get('to'), 'to') }
      } else range = cycle(v.cycleDay, int(query.get('cycles_ago'), 'cycles_ago', { min: 0, max: 120, fallback: 0 }))
      const rows = v.txs.filter((t) => t.ts >= range.start && t.ts < range.end)
      const group = (keyOf) => {
        const sums = new Map()
        for (const t of rows) {
          const g = sums.get(keyOf(t)) ?? { minor: 0, count: 0 }
          sums.set(keyOf(t), { minor: g.minor + t.aed_minor, count: g.count + 1 })
        }
        return [...sums]
      }
      const total = rows.reduce((n, t) => n + t.aed_minor, 0)
      return {
        from: isoUae(range.start),
        to: isoUae(range.end),
        currency: 'AED',
        total: money(total),
        transaction_count: rows.length,
        by_category: group((t) => (v.categories.has(t.category_id) ? t.category_id : null))
          .map(([id, g]) => ({ category: id === null ? null : { id, name: v.categories.get(id).name }, total: money(g.minor), transaction_count: g.count }))
          .sort((a, b) => b.total - a.total),
        by_day: group((t) => uaeDate(t.ts)).map(([date, g]) => ({ date, total: money(g.minor), transaction_count: g.count }))
          .sort((a, b) => (a.date < b.date ? -1 : 1)),
      }
    }],
  ]

  /** Each returns the change to queue and how to show the result. */
  const museWrites = [
    ['POST', /^\/v1\/transactions$/, 201, ({ v, input, changeId }) => {
      const minor = amountMinor(input.amount, 'amount')
      if (minor === 0) throw bad('"amount" must be more than 0.')
      const currency = input.currency ?? 'AED'
      const rate = currency === 'AED' ? 1 : v.rates[currency]
      if (!rate) throw bad(`"currency" must be AED or one of: ${Object.keys(v.rates).join(', ')}.`)
      if (typeof input.merchant !== 'string' || !input.merchant.trim() || input.merchant.length > 120) throw bad('"merchant" must be a text of 1 to 120 characters.')
      const ts = input.date === undefined ? now() : time(input.date, 'date')
      if (ts > now() + DAY_MS) throw bad('"date" must not be in the future.')
      const tx = {
        id: txId(`muse_${changeId}`), ts, merchant: input.merchant.trim(), location: null, amount_minor: minor, currency,
        aed_minor: Math.round(minor * rate), category_id: categoryId(input.category_id ?? null, v.categories), source: 'manual',
      }
      return { change: { type: 'add_transaction', tx }, show: (after) => present(after.txs.find((t) => t.id === tx.id), after.categories) }
    }],

    ['PATCH', /^\/v1\/transactions\/([\w-]+)$/, 200, ({ v, input, params }) => {
      if (!v.txs.some((t) => t.id === params[0])) throw notFound()
      const extra = Object.keys(input).filter((k) => !['category_id', 'apply_to_merchant'].includes(k))
      if (extra.length || !('category_id' in input)) throw bad('Only "category_id" (and optionally "apply_to_merchant") can be changed.')
      if (![undefined, true, false].includes(input.apply_to_merchant)) throw bad('"apply_to_merchant" must be true or false.')
      return {
        change: { type: 'set_category', tx_id: params[0], category_id: categoryId(input.category_id, v.categories), apply_to_merchant: input.apply_to_merchant === true },
        show: (after) => present(after.txs.find((t) => t.id === params[0]), after.categories),
      }
    }],

    ['PATCH', /^\/v1\/budget$/, 200, ({ input }) => ({
      change: { type: 'set_budget', budget_minor: input.budget === null ? 0 : amountMinor(input.budget, 'budget') },
      show: (after) => budgetView(after),
    })],
  ]

  function budgetView(v, range = cycle(v.cycleDay, 0)) {
    const { start, end } = range
    // Categories the phone marks as paid from another budget (such as school) don't count here.
    const spent = v.txs.filter((t) => t.ts >= start && t.ts < end && !v.separate.has(t.category_id)).reduce((n, t) => n + t.aed_minor, 0)
    const daysLeft = Math.max(0, Math.ceil((end - now()) / DAY_MS))
    const set = v.budget > 0
    return {
      currency: 'AED',
      budget: set ? money(v.budget) : null,
      cycle: { from: isoUae(start), to: isoUae(end), days_left_including_today: daysLeft },
      spent: money(spent),
      not_counted_categories: [...v.separate].filter((id) => v.categories.has(id)).map((id) => v.categories.get(id).name),
      remaining: set ? money(v.budget - spent) : null,
      safe_to_spend_per_day: set && daysLeft ? money(Math.max(0, Math.floor((v.budget - spent) / daysLeft))) : null,
    }
  }

  const dashboard = createDashboard({
    store, secret, now, limit, audit, record, view, cycle, budgetView, newKey, wellFormed, sha256, sameText, isoUae, uaeDate, ApiError,
  })

  async function muse(req, url) {
    const { state, hash } = await authenticate(req, 'muse')
    if (req.method === 'GET') {
      for (const [method, re, handle] of museRoutes) {
        const m = re.exec(url.pathname)
        if (!m || method !== req.method) continue
        const result = handle({ state, v: view(state), query: url.searchParams, params: m.slice(1) })
        await recordRead(state, hash, `GET ${url.pathname.replace(/tx_\w+/, '{id}')}`)
        return reply(200, result)
      }
    }
    for (const [method, re, status, handle] of museWrites) {
      const m = re.exec(url.pathname)
      if (!m || method !== req.method) continue
      const input = await body(req)
      const idempotency = req.headers.get('idempotency-key')
      const changeId = idempotency ? sha256(`${method} ${url.pathname} ${idempotency}`).slice(0, 24) : randomBytes(12).toString('hex')
      const fingerprint = sha256(JSON.stringify(input))
      let result
      await store.update((s) => {
        requireMuse(s, hash)
        const before = view(s)
        const { change, show } = handle({ v: before, input, params: m.slice(1), changeId })
        const seen = s.recent?.find((r) => r.id === changeId)
        if (seen) {
          if (seen.fingerprint !== fingerprint) throw new ApiError(409, 'idempotency_conflict', 'This Idempotency-Key was used with a different body.')
          result = show(before)
          return undefined
        }
        s.pending = [...(s.pending ?? []), { id: changeId, ...change }]
        s.recent = [{ id: changeId, fingerprint }, ...(s.recent ?? [])].slice(0, 200)
        audit(s, 'muse', `${method} ${url.pathname}`, change)
        record(s, changeId, 'muse', `${method} ${url.pathname.replace(/tx_\w+/, '{id}')}`)
        result = show(view(s))
        return s
      })
      return reply(status, result)
    }
    const known = [...museRoutes, ...museWrites].filter(([, re]) => re.test(url.pathname)).map(([m]) => m)
    if (known.length) throw new ApiError(405, 'method_not_allowed', `Allowed here: ${known.join(', ')}.`, { allow: known.join(', ') })
    throw notFound()
  }

  /** Reads are logged at most once an hour per endpoint, since every log entry is a storage write. */
  async function recordRead(state, hash, action) {
    const recent = state.audit?.some((a) => a.key === 'muse' && a.action === action && now() - Date.parse(a.at) < READ_AUDIT_INTERVAL_MS)
    if (recent) return
    try {
      await store.update((s) => {
        if (s?.muse_key?.hash !== hash) return undefined
        audit(s, 'muse', action)
        return s
      })
    } catch (e) { console.error('audit failed', e.message) }
  }

  // ---- Phone endpoints
  /** Copies only the listed fields: nothing else the phone might send is ever stored. */
  function cleanSnapshot(input) {
    const text = (s, max = 200) => (typeof s === 'string' ? s.slice(0, max) : null)
    const whole = (n) => { if (!Number.isSafeInteger(n)) throw bad('The snapshot contains an invalid number.'); return n }
    if (!Array.isArray(input?.transactions) || !Array.isArray(input.categories) || typeof input.settings !== 'object') throw bad('The snapshot is incomplete.')
    return {
      transactions: input.transactions.map((t) => ({
        id: text(t.id, 40), ts: whole(t.ts), merchant: text(t.merchant), location: text(t.location), amount_minor: whole(t.amount_minor),
        currency: text(t.currency, 3), aed_minor: whole(t.aed_minor), category_id: t.category_id == null ? null : whole(t.category_id),
        source: t.source === 'manual' ? 'manual' : 'card',
      })),
      categories: input.categories.map((c) => ({ id: whole(c.id), name: text(c.name), icon: text(c.icon, 16) })),
      settings: {
        budget_minor: whole(input.settings.budget_minor), cycle_start_day: whole(input.settings.cycle_start_day),
        rates: Object.fromEntries(Object.entries(input.settings.rates ?? {}).filter(([k, r]) => /^[A-Z]{3}$/.test(k) && r > 0)),
        separate_category_ids: (Array.isArray(input.settings.separate_category_ids) ? input.settings.separate_category_ids : []).map(whole),
      },
    }
  }

  const deviceView = (s) => ({
    pending: s.pending ?? [],
    muse_key: s.muse_key ? { created_at: s.muse_key.created_at } : null,
    dot: {
      sessions: (s.dot?.sessions ?? []).filter((x) => x.expires > now()).length,
      signed_in_at: s.dot?.sessions?.at(-1)?.created_at ?? null,
      write: s.dot?.write === true,
      changes: (s.history ?? []).filter((h) => h.by === 'dot').slice(0, 5).map(({ at, summary, status }) => ({ at, summary, status })),
    },
    activity: (s.audit ?? []).filter((a) => a.key === 'muse').slice(0, 10).map(({ at, action }) => ({ at, action })),
  })

  async function device(req, url) {
    const route = `${req.method} ${url.pathname}`
    if (route === 'POST /device/pair') {
      limit('pair', PAIR_ATTEMPTS_PER_MINUTE)
      const { code } = await body(req)
      if (typeof code !== 'string' || !sameText(code.trim().toUpperCase(), pairingCode.toUpperCase())) {
        throw new ApiError(401, 'wrong_code', 'That pairing code is not correct.')
      }
      const key = newKey('dev')
      await store.update((s) => {
        // A newly paired phone starts empty: the pairing code alone never gives access to data already here.
        const next = { device_key_hash: sha256(key), audit: s?.audit }
        audit(next, 'phone', 'paired')
        return next
      })
      return reply(201, { device_key: key })
    }

    const { hash } = await authenticate(req, 'dev')
    const change = async (fn) => {
      let result
      await store.update(async (s) => {
        if (s?.device_key_hash !== hash) throw new ApiError(401, 'unauthorized', 'Another phone was connected.')
        const out = await fn(s)
        result = out.result ?? deviceView(out.state ?? s)
        return out.state
      })
      return result
    }

    switch (route) {
      case 'POST /device/sync': {
        const input = await body(req)
        const snapshot = cleanSnapshot(input.snapshot)
        const applied = new Set(Array.isArray(input.applied) ? input.applied : [])
        return reply(200, await change((s) => {
          const pending = (s.pending ?? []).filter((c) => !applied.has(c.id))
          const unchanged = pending.length === (s.pending ?? []).length && JSON.stringify(s.snapshot) === JSON.stringify(snapshot)
          if (unchanged && now() - Date.parse(s.synced_at) < SYNC_TIME_STEP_MS) return {}
          // The phone reports how many items of a change it left alone because they were edited there meanwhile.
          const skipped = new Map((Array.isArray(input.conflicts) ? input.conflicts : []).map((c) => [c.id, c]))
          const history = (s.history ?? []).map((h) => {
            if (!applied.has(h.id)) return h
            const c = skipped.get(h.id)
            const status = !c ? 'applied' : c.skipped >= c.total ? 'skipped: changed on the phone' : `applied, ${Number(c.skipped)} skipped: changed on the phone`
            return { ...h, status }
          })
          return { state: { ...s, snapshot, pending, history, synced_at: isoUae(now()) } }
        }))
      }
      case 'POST /device/muse-key': {
        const key = newKey('muse')
        await change((s) => {
          audit(s, 'phone', 'created Muse key')
          return { state: { ...s, muse_key: { hash: sha256(key), created_at: isoUae(now()) } } }
        })
        return reply(201, { key })
      }
      case 'DELETE /device/muse-key':
        return reply(200, await change((s) => {
          audit(s, 'phone', 'revoked Muse key')
          return { state: { ...s, muse_key: null } }
        }))
      case 'POST /device/dot-code': {
        const code = newDotCode()
        const expires = now() + CODE_LIFETIME_MS
        await change((s) => {
          audit(s, 'phone', 'created Dot code')
          return { state: { ...s, dot: { ...s.dot, sessions: s.dot?.sessions ?? [], code: { hash: sha256(code.replaceAll('-', '')), expires } } } }
        })
        return reply(201, { code, expires_at: isoUae(expires), url: `${url.origin}/dashboard` })
      }
      case 'POST /device/dot-write':
        return reply(200, await change((s) => {
          audit(s, 'phone', 'allowed Dot to make changes')
          return { state: { ...s, dot: { sessions: [], ...s.dot, write: true } } }
        }))
      case 'DELETE /device/dot-write':
        return reply(200, await change((s) => {
          audit(s, 'phone', 'stopped Dot making changes')
          return { state: { ...s, ...cancelDot(s), dot: { sessions: [], ...s.dot, write: false } } }
        }))
      case 'DELETE /device/dot':
        return reply(200, await change((s) => {
          audit(s, 'phone', 'revoked Dot')
          return { state: { ...s, ...cancelDot(s), dot: null } }
        }))
      case 'DELETE /device':
        await store.clear()
        return reply(200, { deleted: true })
      default:
        throw notFound()
    }
  }

  return async function handle(req) {
    try {
      const url = new URL(req.url)
      if (url.pathname === '/openapi.json') return reply(200, openapi(url.origin))
      if (url.pathname === '/') return reply(200, { service: 'ADCB Tracker API', docs: '/openapi.json' })
      if (url.pathname.startsWith('/v1/')) return await muse(req, url)
      if (url.pathname.startsWith('/device')) return await device(req, url)
      if (url.pathname === '/dashboard' || url.pathname.startsWith('/dashboard/')) return await dashboard(req, url)
      throw notFound()
    } catch (e) {
      if (e instanceof ApiError) return reply(e.status, { error: { code: e.code, message: e.message } }, e.headers)
      console.error(e)
      return reply(500, { error: { code: 'internal_error', message: 'Something went wrong. Please try again.' } })
    }
  }
}
