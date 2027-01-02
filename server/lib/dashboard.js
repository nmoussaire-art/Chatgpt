import { createHmac, randomBytes, randomInt } from 'node:crypto'
import { Invalid, plan } from './changes.js'

/**
 * Web pages for Dot (ChatGPT), view-only unless the phone allows changes. Server-rendered, no scripts. Sign-in uses a one-time code made on the
 * phone and gives a session cookie that is only accepted here, never by /v1 or /device.
 */
export const CODE_LIFETIME_MS = 10 * 60_000
const SESSION_LIFETIME_S = 180 * 86400
const MAX_SESSIONS = 5
const PAGE_SIZE = 100
const CONFIRM_LIFETIME_MS = 10 * 60_000
const COOKIE = '__Host-adcb_dot'
const ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789'

export const newDotCode = () =>
  [0, 1, 2].map(() => Array.from({ length: 4 }, () => ALPHABET[randomInt(ALPHABET.length)]).join('')).join('-')

const esc = (value) => String(value ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c])
const aed = (minor) => `AED ${(minor / 100).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`

const HEADERS = {
  'content-type': 'text/html; charset=utf-8',
  'cache-control': 'no-store',
  'content-security-policy': "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
  'referrer-policy': 'same-origin',
  'x-content-type-options': 'nosniff',
  'x-frame-options': 'DENY',
  'x-robots-tag': 'noindex, nofollow',
  'strict-transport-security': 'max-age=63072000',
}

const page = (status, title, content, headers = {}) =>
  new Response(`<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>${esc(title)}</title><style>
body{font:15px/1.45 system-ui,sans-serif;background:#0b0d10;color:#eef1f4;margin:0 auto;max-width:860px;padding:16px}
a{color:#3ddcaa} h1{font-size:22px} h2{font-size:17px;margin-top:28px} .m{color:#9aa4af} .big{font-size:28px;font-weight:700}
table{width:100%;border-collapse:collapse} th,td{text-align:left;padding:6px 8px;border-bottom:1px solid #222830;vertical-align:top} .r{text-align:right;white-space:nowrap}
.cards{display:flex;flex-wrap:wrap;gap:10px} .card{background:#15181d;border-radius:12px;padding:12px 16px;flex:1 1 180px}
input,select,button{font:inherit;padding:8px 10px;border-radius:8px;border:1px solid #333b45;background:#15181d;color:inherit}
button{background:#3ddcaa;color:#06231a;border:0;font-weight:600;cursor:pointer} form.inline{display:flex;flex-wrap:wrap;gap:8px;align-items:center}
</style><body>${content}</body></html>`, { status, headers: { ...HEADERS, ...headers } })

const redirect = (location, headers = {}) => new Response(null, { status: 303, headers: { ...HEADERS, location, ...headers } })
const cookie = (value, maxAge) => `${COOKIE}=${value}; Path=/; Max-Age=${maxAge}; HttpOnly; Secure; SameSite=Lax`

const loginPage = (status, message) => page(status, 'Sign in · ADCB Tracker', `<h1>ADCB Tracker dashboard</h1>
<p class="m">Enter the one-time code from the app: <b>Settings → Dot dashboard → Create sign-in code</b>. It works once, for 10 minutes.</p>
${message ? `<p role="alert"><b>${esc(message)}</b></p>` : ''}
<form class="inline" method="post" action="/dashboard/login"><label>Sign-in code <input name="code" autocomplete="one-time-code" autocapitalize="characters" required maxlength="20" size="18"></label><button>Sign in</button></form>`)

export function createDashboard({ store, secret, record, now, limit, audit, view, cycle, budgetView, newKey, wellFormed, sha256, sameText, isoUae, uaeDate, ApiError }) {
  /** The stored state if the request carries a live session, otherwise null. Never writes. */
  async function session(req) {
    const token = new RegExp(`(?:^|;\\s*)${COOKIE}=([\\w]+)`).exec(req.headers.get('cookie') ?? '')?.[1]
    if (!token || !wellFormed(token, 'web')) return null
    const hash = sha256(token)
    limit(hash, 60)
    const state = await store.read()
    const live = state?.dot?.sessions?.some((s) => s.expires > now() && sameText(s.hash, hash))
    return live ? { state, hash } : null
  }

  async function signIn(req) {
    limit('dot-login', 5)
    const text = await req.text()
    const code = text.length < 200 ? (new URLSearchParams(text).get('code') ?? '').toUpperCase().replace(/[^A-Z0-9]/g, '') : ''
    const wrong = new ApiError(401, 'wrong_code', 'That code is wrong, already used or older than 10 minutes. Create a new one in the app.')
    if (code.length !== 12) throw wrong
    const token = newKey('web')
    await store.update((s) => {
      const expected = s?.dot?.code
      if (!expected || expected.expires <= now() || !sameText(expected.hash, sha256(code))) throw wrong
      const sessions = [
        ...(s.dot.sessions ?? []).filter((x) => x.expires > now()),
        { hash: sha256(token), created_at: isoUae(now()), expires: now() + SESSION_LIFETIME_S * 1000 },
      ].slice(-MAX_SESSIONS)
      const next = { ...s, dot: { sessions, write: s.dot.write } } // dropping the code makes it single-use
      audit(next, 'dot', 'signed in')
      return next
    })
    return redirect('/dashboard', { 'set-cookie': cookie(token, SESSION_LIFETIME_S) })
  }

  const when = (iso) => (iso ? `${iso.slice(0, 16).replace('T', ' ')} (UAE time)` : 'never')
  const label = (range) => `${uaeDate(range.start)} to ${uaeDate(range.end - 1)}`

  function render(state, query) {
    const v = view(state)
    const canWrite = state.dot?.write === true
    const oldest = v.txs.at(-1)?.ts
    const cycles = []
    for (let ago = 0; ago < 36; ago++) {
      const range = cycle(v.cycleDay, ago)
      if (ago > 0 && (oldest === undefined || range.end <= oldest)) break
      cycles.push({ ago, ...range, rows: v.txs.filter((t) => t.ts >= range.start && t.ts < range.end) })
    }
    const sum = (rows) => rows.reduce((n, t) => n + t.aed_minor, 0)
    const ago = Math.min(Math.max(Number.parseInt(query.get('cycle') ?? '0', 10) || 0, 0), cycles.length - 1)
    const selected = cycles[ago]
    const budget = budgetView(v, selected)
    const current = ago === 0

    const nameOf = (t) => v.categories.get(t.category_id)?.name ?? 'Uncategorized'
    const groups = new Map()
    for (const t of selected.rows) {
      const g = groups.get(nameOf(t)) ?? { total: 0, count: 0 }
      groups.set(nameOf(t), { total: g.total + t.aed_minor, count: g.count + 1 })
    }
    const total = sum(selected.rows)

    const q = (query.get('q') ?? '').trim().slice(0, 80)
    const category = query.get('category') ?? ''
    const all = query.get('all') === '1'
    const needle = q.toLowerCase()
    const found = (all ? v.txs : selected.rows).filter((t) =>
      (!needle || `${t.merchant ?? ''} ${t.location ?? ''} ${nameOf(t)}`.toLowerCase().includes(needle)) && (!category || nameOf(t) === category))
    const pages = Math.max(1, Math.ceil(found.length / PAGE_SIZE))
    const pageNo = Math.min(Math.max(Number.parseInt(query.get('page') ?? '1', 10) || 1, 1), pages)
    const link = (changes) => {
      const p = new URLSearchParams({ cycle: String(ago), ...(q && { q }), ...(category && { category }), ...(all && { all: '1' }), ...changes })
      return esc(`/dashboard?${p}`)
    }
    const card = (name, value, note = '') => `<div class="card"><div class="m">${name}</div><div class="big">${value}</div><div class="m">${note}</div></div>`
    const money = (value) => (value === null ? 'No budget' : aed(Math.round(value * 100)))
    const notCounted = budget.not_counted_categories.length ? esc(`, not counting ${budget.not_counted_categories.join(', ')}`) : ''
    const categoryNames = [...new Set([...v.categories.values()].map((c) => c.name)), 'Uncategorized']

    return page(200, 'ADCB Tracker', `
<form method="post" action="/dashboard/logout" style="float:right"><button>Sign out</button></form>
<h1>ADCB Tracker</h1>
<p class="m">${canWrite ? '<b>Changes are allowed</b> (turned on from the phone)' : 'View only'} · Phone last synced: <b>${esc(when(state.synced_at))}</b></p>
${canWrite ? '' : '<p class="m">To allow changes, the owner turns on <b>Settings → Dot dashboard → Allow Dot to make changes</b> in the phone app (version 2.9 or later), then reloads this page. No new sign-in code is needed.</p>'}
<p>${canWrite ? '<a href="/dashboard/manage">Add expense, budget and categories</a> · ' : ''}<a href="/dashboard/history">Change history</a></p>
<form class="inline" method="get" action="/dashboard"><label>Billing cycle <select name="cycle">${cycles
      .map((c) => `<option value="${c.ago}"${c.ago === ago ? ' selected' : ''}>${label(c)}${c.ago === 0 ? ' (current)' : ''}</option>`).join('')}</select></label><button>Show</button></form>
<h2>${current ? 'Current' : 'Past'} cycle: ${label(selected)}</h2>
<div class="cards">
${card('Total spending', aed(total), `${selected.rows.length} transactions, refunds subtracted`)}
${current ? card('Budget remaining', money(budget.remaining), budget.budget === null ? '' : `of ${money(budget.budget)} budget${notCounted}`)
      + card('Safe to spend per day', money(budget.safe_to_spend_per_day), `${budget.cycle.days_left_including_today} days left including today`)
      : card('Against today’s budget', v.budget > 0 ? money(budget.remaining) : 'No budget', v.budget > 0 ? `left over at cycle end (past budgets are not stored)${notCounted}` : '')}
</div>
<h2>By category</h2>
<table><tr><th>Category</th><th class="r">Transactions</th><th class="r">Total</th></tr>${[...groups]
      .sort((a, b) => b[1].total - a[1].total)
      .map(([name, g]) => `<tr><td><a href="${link({ category: name, page: '1' })}#transactions">${esc(name)}</a></td><td class="r">${g.count}</td><td class="r">${aed(g.total)}</td></tr>`).join('')
      || '<tr><td colspan="3">Nothing in this cycle.</td></tr>'}</table>
<h2 id="transactions">Transactions</h2>
<form class="inline" method="get" action="/dashboard#transactions"><input type="hidden" name="cycle" value="${ago}">
<input name="q" value="${esc(q)}" placeholder="Merchant, city or category" aria-label="Search">
<select name="category" aria-label="Category"><option value="">All categories</option>${categoryNames
      .map((n) => `<option${n === category ? ' selected' : ''}>${esc(n)}</option>`).join('')}</select>
<label><input type="checkbox" name="all" value="1"${all ? ' checked' : ''}> all cycles</label><button>Search</button></form>
<p class="m">${found.length} found · total ${aed(sum(found))}${pages > 1 ? ` · page ${pageNo} of ${pages}` : ''}</p>
<table><tr><th>Date</th><th>Merchant</th><th>Category</th><th class="r">Amount</th></tr>${found.slice((pageNo - 1) * PAGE_SIZE, pageNo * PAGE_SIZE)
      .map((t) => `<tr><td>${isoUae(t.ts).slice(0, 16).replace('T', ' ')}</td><td>${esc(t.merchant ?? 'Unknown merchant')}<div class="m">${esc(t.location)}</div></td><td>${esc(nameOf(t))}${canWrite ? `<div><a href="/dashboard/edit?tx=${esc(t.id)}">Change</a></div>` : ''}${t.pending ? '<div class="m">waiting for phone</div>' : ''}</td><td class="r">${aed(t.aed_minor)}${
        t.currency === 'AED' ? '' : `<div class="m">${esc(t.currency)} ${(t.amount_minor / 100).toFixed(2)}</div>`}${t.amount_minor < 0 ? '<div class="m">refund</div>' : ''}</td></tr>`).join('')}</table>
<p>${pageNo > 1 ? `<a href="${link({ page: String(pageNo - 1) })}#transactions">← Newer</a> ` : ''}${pageNo < pages ? `<a href="${link({ page: String(pageNo + 1) })}#transactions">Older →</a>` : ''}</p>
<h2>All cycles</h2>
<table><tr><th>Cycle</th><th class="r">Transactions</th><th class="r">Total</th></tr>${cycles
      .map((c) => `<tr><td><a href="/dashboard?cycle=${c.ago}">${label(c)}</a></td><td class="r">${c.rows.length}</td><td class="r">${aed(sum(c.rows))}</td></tr>`).join('')}</table>`)
  }

  // ---- Changes. Nothing is queued without a preview: the confirm button carries a signed copy of the request.
  const mac = (text) => createHmac('sha256', secret).update('confirm:' + text).digest('base64url')
  const sign = (data) => {
    const body = Buffer.from(JSON.stringify(data)).toString('base64url')
    return `${body}.${mac(body)}`
  }
  function unsign(token, hash) {
    const [body, signature] = String(token).split('.')
    if (!body || !signature || !sameText(signature, mac(body))) throw new Invalid('That confirmation is not valid. Start again.')
    const data = JSON.parse(Buffer.from(body, 'base64url'))
    if (data.session !== hash) throw new Invalid('That confirmation belongs to another sign-in. Start again.')
    if (data.expires <= now()) throw new Invalid('The preview is older than 10 minutes. Start again.')
    return data
  }
  const helpers = { now: () => now(), uaeDate, money: aed }
  const fingerprint = (p) => sha256(JSON.stringify(p.seen))
  const back = '<p><a href="/dashboard">← Back to the dashboard</a></p>'

  const options = (v, selected) => `<option value="">Uncategorized</option>${[...v.categories.values()]
    .sort((a, b) => a.name.localeCompare(b.name))
    .map((c) => `<option value="${c.id}"${c.id === selected ? ' selected' : ''}>${esc(c.name)}</option>`).join('')}`

  function editPage(v, id) {
    const t = v.txs.find((x) => x.id === id)
    if (!t) return page(404, 'Not found', `<p>That transaction does not exist.</p>${back}`)
    const same = t.merchant ? v.txs.filter((x) => x.merchant && x.merchant.toLowerCase().trim() === t.merchant.toLowerCase().trim()).length : 0
    return page(200, 'Change category', `${back}<h1>Change category</h1>
<p><b>${esc(t.merchant ?? 'Unknown merchant')}</b><br>${isoUae(t.ts).slice(0, 16).replace('T', ' ')} · ${aed(t.aed_minor)}</p>
<form method="post" action="/dashboard/preview"><input type="hidden" name="op" value="category"><input type="hidden" name="tx" value="${esc(t.id)}">
<p><label>New category <select name="category">${options(v, t.category_id)}</select></label></p>
<p><label><input type="radio" name="scope" value="one" checked> Only this transaction</label><br>
${t.merchant ? `<label><input type="radio" name="scope" value="merchant"> All ${same} transaction(s) from ${esc(t.merchant)}</label><br>
<label><input type="checkbox" name="future" value="1"> …and future ones from this merchant (applies with "All")</label>` : ''}</p>
<button>Preview change</button></form>`)
  }

  function managePage(v) {
    return page(200, 'Manage', `${back}<h1>Manage</h1><p class="m">Every change shows a preview before anything is saved.</p>
<h2>Add a manual expense</h2><form class="inline" method="post" action="/dashboard/preview"><input type="hidden" name="op" value="expense">
<input name="merchant" placeholder="Merchant or description" aria-label="Merchant" required maxlength="120">
<input name="amount" placeholder="Amount" aria-label="Amount" inputmode="decimal" required size="10">
<select name="currency" aria-label="Currency">${['AED', ...Object.keys(v.rates)].map((c) => `<option>${esc(c)}</option>`).join('')}</select>
<input type="date" name="date" aria-label="Date" value="${uaeDate(now())}" max="${uaeDate(now())}">
<select name="category" aria-label="Category">${options(v, null)}</select><button>Preview</button></form>
<h2>Budget per billing cycle</h2><form class="inline" method="post" action="/dashboard/preview"><input type="hidden" name="op" value="budget">
<input name="amount" aria-label="Budget in AED" inputmode="decimal" value="${v.budget ? v.budget / 100 : ''}" placeholder="AED, empty for none"><button>Preview</button></form>
<h2>New category</h2><form class="inline" method="post" action="/dashboard/preview"><input type="hidden" name="op" value="new_category">
<input name="name" placeholder="Name" aria-label="Name" required maxlength="40"><input name="icon" placeholder="Emoji (optional)" aria-label="Emoji" size="14"><button>Preview</button></form>
<h2>Rename a category</h2><form class="inline" method="post" action="/dashboard/preview"><input type="hidden" name="op" value="rename">
<select name="category" aria-label="Category">${options(v, null)}</select><input name="name" placeholder="New name" aria-label="New name" required maxlength="40"><button>Preview</button></form>`)
  }

  const historyPage = (state) => page(200, 'Change history', `${back}<h1>Change history</h1>
<table><tr><th>When (UAE)</th><th>By</th><th>Change</th><th>Status</th></tr>${(state.history ?? [])
    .map((h) => `<tr><td>${esc(h.at.slice(0, 16).replace('T', ' '))}</td><td>${esc(h.by)}</td><td>${esc(h.summary)}</td><td>${esc(h.status)}</td></tr>`).join('')
    || '<tr><td colspan="4">No changes yet.</td></tr>'}</table>`)

  function previewPage(p, spec, hash, notice = '') {
    const token = sign({ spec, seen: fingerprint(p), session: hash, expires: now() + CONFIRM_LIFETIME_MS })
    const duplicates = p.duplicates?.length
      ? `<p role="alert"><b>This looks like a duplicate:</b> ${p.duplicates.length} expense(s) with the same merchant, amount and date already exist.</p>
<p><label><input type="checkbox" name="anyway" value="1" required> Add it anyway</label></p>` : ''
    return page(200, 'Confirm change', `${back}<h1>Confirm this change</h1>${notice ? `<p role="alert"><b>${esc(notice)}</b></p>` : ''}
<p class="big" style="font-size:19px">${esc(p.title)}</p>${p.notes.map((n) => `<p>${esc(n)}</p>`).join('')}
${p.rows.length ? `<p class="m">${p.rows.length} transaction(s) will change:</p><table><tr><th>Date</th><th>Merchant</th><th>From → to</th><th class="r">Amount</th></tr>${p.rows
      .map((row) => `<tr><td>${isoUae(row.tx.ts).slice(0, 10)}</td><td>${esc(row.tx.merchant ?? 'Unknown merchant')}</td><td>${esc(row.from)} → ${esc(row.to)}</td><td class="r">${aed(row.tx.aed_minor)}</td></tr>`).join('')}</table>` : ''}
<form method="post" action="/dashboard/confirm">${duplicates}<input type="hidden" name="token" value="${token}"><p><button>Confirm change</button> <a href="/dashboard">Cancel</a></p></form>
<p class="m">Nothing has been saved yet.</p>`)
  }

  const allowed = (state) => { if (state?.dot?.write !== true) throw new ApiError(403, 'read_only', 'Changes are not allowed. Turn them on in the app first.') }

  async function form(req) {
    const text = await req.text()
    if (text.length > 20_000) throw new Invalid('That request is too large.')
    return Object.fromEntries(new URLSearchParams(text))
  }

  async function preview(req, { state, hash }) {
    allowed(state)
    const input = await form(req)
    const nonce = randomBytes(12).toString('hex')
    // Only these fields are taken from the browser; ids are chosen here.
    const spec = {
      op: input.op, tx: input.tx, scope: input.scope, future: input.future === '1', category: input.category ?? '', name: input.name,
      icon: input.icon, amount: (input.amount ?? '').trim(), merchant: input.merchant, currency: input.currency, date: input.date,
      nonce, at: now(), id: 1_000_000_000 + randomInt(1_000_000_000), txId: 'tx_' + sha256(`muse_${nonce}`).slice(0, 20),
    }
    return previewPage(plan(spec, view(state), helpers), spec, hash)
  }

  async function confirm(req, { state, hash }) {
    allowed(state)
    const input = await form(req)
    const data = unsign(input.token, hash)
    const { spec } = data
    let response
    await store.update((s) => {
      allowed(s)
      if (!s.dot.sessions.some((x) => x.hash === hash)) throw new ApiError(401, 'signed_out', 'You were signed out.')
      if (s.history?.some((h) => h.id === spec.nonce)) {
        response = redirect('/dashboard/history') // a second click or retry: already saved
        return undefined
      }
      const p = plan(spec, view(s), helpers)
      if (fingerprint(p) !== data.seen) {
        response = previewPage(p, spec, hash, 'The data changed after your preview. Check the updated list and confirm again.')
        return undefined
      }
      if (p.duplicates?.length && input.anyway !== '1') {
        response = previewPage(p, spec, hash)
        return undefined
      }
      const next = { ...s, pending: [...(s.pending ?? []), { id: spec.nonce, by: 'dot', ...p.change }] }
      record(next, spec.nonce, 'dot', p.title)
      audit(next, 'dot', p.title)
      response = page(200, 'Saved', `<h1>Saved</h1><p><b>${esc(p.title)}</b></p>
<p>It shows here now and reaches the phone at its next sync, usually within an hour.</p><p><a href="/dashboard/history">Change history</a></p>${back}`)
      return next
    })
    return response
  }

  return async function handle(req, url) {
    try {
      const route = `${req.method === 'HEAD' ? 'GET' : req.method} ${url.pathname}`
      if (req.method === 'POST') {
        // Refuses forms posted from other sites.
        const origin = req.headers.get('origin')
        if (req.headers.get('sec-fetch-site') === 'cross-site' || (origin && origin !== 'null' && new URL(origin).host !== url.host)) {
          return page(403, 'Refused', '<p>This request came from another site.</p>')
        }
      }
      if (route === 'GET /dashboard/login') return (await session(req)) ? redirect('/dashboard') : loginPage(200)
      if (route === 'POST /dashboard/login') return await signIn(req)
      if (route === 'GET /dashboard') {
        const s = await session(req)
        return s ? render(s.state, url.searchParams) : redirect('/dashboard/login')
      }
      if (route === 'POST /dashboard/logout') {
        const s = await session(req)
        if (s) {
          await store.update((state) => (state?.dot ? { ...state, dot: { ...state.dot, sessions: state.dot.sessions.filter((x) => x.hash !== s.hash) } } : undefined))
        }
        return redirect('/dashboard/login', { 'set-cookie': cookie('', 0) })
      }
      const pages = {
        'GET /dashboard/edit': (s) => { allowed(s.state); return editPage(view(s.state), url.searchParams.get('tx')) },
        'GET /dashboard/manage': (s) => { allowed(s.state); return managePage(view(s.state)) },
        'GET /dashboard/history': (s) => historyPage(s.state),
        'POST /dashboard/preview': (s) => preview(req, s),
        'POST /dashboard/confirm': (s) => confirm(req, s),
      }
      if (pages[route]) {
        const s = await session(req)
        return s ? await pages[route](s) : redirect('/dashboard/login')
      }
      return page(405, 'Not allowed', '<p>Not available.</p>', { allow: 'GET' })
    } catch (e) {
      if (e instanceof Invalid) return page(400, 'Not possible', `<h1>That change isn't possible</h1><p role="alert">${esc(e.message)}</p>${back}`)
      if (!(e instanceof ApiError)) throw e
      if (e.status === 403) return page(403, 'View only', `<h1>View only</h1><p>${esc(e.message)}</p>${back}`)
      return e.status === 429
        ? page(429, 'Slow down', '<p>Too many attempts. Wait a minute and try again.</p>', e.headers)
        : loginPage(e.status, e.message)
    }
  }
}
