/**
 * The changes Dot can ask for. `plan` turns a request into what the preview shows and what gets queued for the
 * phone. It runs again when the user confirms; if `seen` differs, the data moved since the preview.
 */
export const normalizeMerchant = (m) => (m ?? '').toLowerCase().replace(/\s+/g, ' ').trim()

export class Invalid extends Error {}
const fail = (message) => { throw new Invalid(message) }

const name = (value, categories, except) => {
  const text = String(value ?? '').replace(/\s+/g, ' ').trim()
  if (!text || text.length > 40) fail('A category name needs 1 to 40 characters.')
  if (text.toLowerCase() === 'uncategorized') fail('"Uncategorized" is reserved.')
  if ([...categories.values()].some((c) => c.id !== except && c.name.toLowerCase() === text.toLowerCase())) fail(`A category called "${text}" already exists.`)
  return text
}

/** `""` means uncategorized. */
const category = (value, categories) => {
  if (value === '' || value === null) return null
  const id = Number(value)
  if (!categories.has(id)) fail('That category does not exist.')
  return id
}

export const toMinor = (value, label) => {
  const text = String(value ?? '').trim().replace(/,/g, '')
  if (!/^\d{1,9}(\.\d{1,2})?$/.test(text)) fail(`${label} must be a number such as 45 or 45.50.`)
  return Math.round(Number(text) * 100)
}

export function plan(spec, v, { now, uaeDate, money }) {
  const categoryName = (id) => v.categories.get(id)?.name ?? 'Uncategorized'
  switch (spec.op) {
    case 'category': {
      const target = v.txs.find((t) => t.id === spec.tx) ?? fail('That transaction no longer exists.')
      const to = category(spec.category, v.categories)
      const merchant = normalizeMerchant(target.merchant)
      const wholeMerchant = spec.scope === 'merchant'
      if (wholeMerchant && !merchant) fail('This transaction has no merchant name, so only it can be changed.')
      const matching = wholeMerchant ? v.txs.filter((t) => normalizeMerchant(t.merchant) === merchant) : [target]
      const affected = matching.filter((t) => (v.categories.has(t.category_id) ? t.category_id : null) !== to)
      const remember = wholeMerchant && spec.future === true
      if (!affected.length && !remember) fail('Nothing would change: it is already in that category.')
      const items = affected.map((t) => ({ tx_id: t.id, from: v.categories.has(t.category_id) ? t.category_id : null }))
      return {
        title: wholeMerchant ? `Move ${affected.length} "${target.merchant}" transaction(s) to ${categoryName(to)}` : `Move "${target.merchant ?? 'Unknown merchant'}" to ${categoryName(to)}`,
        notes: wholeMerchant ? [remember ? `Future transactions from this merchant will also go to ${categoryName(to)}.` : 'Future transactions from this merchant are not affected.'] : [],
        rows: affected.map((t) => ({ tx: t, from: categoryName(t.category_id), to: categoryName(to) })),
        change: { type: 'set_categories', items, category_id: to, merchant: target.merchant, remember, at: now() },
        seen: [items, to, v.categories.get(to)?.name ?? null],
      }
    }
    case 'new_category': {
      const text = name(spec.name, v.categories)
      const icon = [...String(spec.icon ?? '').trim()].slice(0, 4).join('') || '📦'
      return {
        title: `Create the category ${icon} ${text}`, notes: [], rows: [],
        change: { type: 'create_category', category: { id: spec.id, name: text, icon, color: '#9E9E9E' } },
        seen: [text.toLowerCase()],
      }
    }
    case 'rename': {
      const id = category(spec.category, v.categories) ?? fail('Choose a category to rename.')
      const from = v.categories.get(id).name
      const text = name(spec.name, v.categories, id)
      if (text === from) fail('That is already its name.')
      const count = v.txs.filter((t) => t.category_id === id).length
      return {
        title: `Rename "${from}" to "${text}"`, notes: [`${count} transaction(s) are in this category. They stay in it.`], rows: [],
        change: { type: 'rename_category', category_id: id, from, name: text },
        seen: [id, from],
      }
    }
    case 'budget': {
      const minor = spec.amount === '' ? 0 : toMinor(spec.amount, 'The budget')
      if (minor === v.budget) fail('That is already the budget.')
      const show = (m) => (m ? money(m) : 'no budget')
      return {
        title: `Change the budget per billing cycle from ${show(v.budget)} to ${show(minor)}`, notes: [], rows: [],
        change: { type: 'set_budget', budget_minor: minor, from: v.budget },
        seen: [v.budget],
      }
    }
    case 'expense': {
      const minor = toMinor(spec.amount, 'The amount')
      if (!minor) fail('The amount must be more than 0.')
      const merchant = String(spec.merchant ?? '').replace(/\s+/g, ' ').trim()
      if (!merchant || merchant.length > 120) fail('Enter a merchant or description of up to 120 characters.')
      const currency = spec.currency || 'AED'
      const rate = currency === 'AED' ? 1 : v.rates[currency]
      if (!rate) fail('That currency is not available.')
      const today = uaeDate(now())
      const date = spec.date || today
      if (!/^\d{4}-\d{2}-\d{2}$/.test(date) || Number.isNaN(Date.parse(date)) || date > today) fail('Enter a date that is today or earlier.')
      const ts = date === today ? spec.at : Date.parse(`${date}T12:00:00+04:00`)
      const to = category(spec.category ?? '', v.categories)
      const tx = { id: spec.txId, ts, merchant, location: null, amount_minor: minor, currency, aed_minor: Math.round(minor * rate), category_id: to, source: 'manual' }
      const similar = v.txs.filter((t) => t.id !== tx.id && t.amount_minor === minor && t.currency === currency && uaeDate(t.ts) === date && normalizeMerchant(t.merchant) === normalizeMerchant(merchant))
      return {
        title: `Add a manual expense: ${merchant}, ${currency} ${(minor / 100).toFixed(2)} on ${date}, ${categoryName(to)}`,
        notes: [], rows: [], duplicates: similar,
        change: { type: 'add_transaction', tx },
        seen: [similar.map((t) => t.id), to, v.categories.get(to)?.name ?? null, rate],
      }
    }
    default:
      return fail('Unknown change.')
  }
}
