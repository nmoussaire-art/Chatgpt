const ref = (name) => ({ $ref: `#/components/schemas/${name}` })
const json = (schema) => ({ content: { 'application/json': { schema } } })
const ok = (description, schema) => ({ description, ...json(schema) })
const query = (name, description, schema = { type: 'string' }) => ({ name, in: 'query', description, schema })
const id = { name: 'id', in: 'path', required: true, schema: { type: 'string' } }
const idempotency = {
  name: 'Idempotency-Key', in: 'header', schema: { type: 'string' },
  description: 'Any unique text. Repeating a request with the same key never applies it twice.',
}
const errors = {
  400: { $ref: '#/components/responses/Error' }, 401: { $ref: '#/components/responses/Error' }, 429: { $ref: '#/components/responses/Error' },
}
const number = { type: 'number' }
const string = { type: 'string' }
const time = { type: 'string', format: 'date-time' }
const nullable = (schema) => ({ anyOf: [schema, { type: 'null' }] })
const object = (properties, required) => ({ type: 'object', properties, ...(required ? { required } : {}) })
const list = (items) => ({ type: 'array', items })

export const openapi = (origin) => ({
  openapi: '3.1.0',
  info: {
    title: 'ADCB Tracker API',
    version: '1.0.0',
    description:
      "One person's card spending. Amounts are decimals; totals are in AED and net of refunds (negative amounts). Times are UAE time. " +
      'Changes show up here immediately with sync_status "pending" and reach the phone app at its next sync. Nothing can be deleted through this API. ' +
      'Limit: 60 requests per minute; a 429 response carries Retry-After.',
  },
  servers: [{ url: origin }],
  security: [{ apiKey: [] }],
  paths: {
    '/v1/me': { get: { operationId: 'getMe', summary: 'Check the connection and when the phone last synced', responses: { 200: ok('Key owner', ref('Me')), ...errors } } },
    '/v1/transactions': {
      get: {
        operationId: 'listTransactions', summary: 'List transactions, newest first',
        parameters: [
          query('limit', '1 to 200, default 50', { type: 'integer', minimum: 1, maximum: 200, default: 50 }),
          query('cursor', 'next_cursor of the previous page'),
          query('from', 'Date (2026-12-24) or ISO 8601 time; inclusive'),
          query('to', 'Date or ISO 8601 time; exclusive'),
          query('category_id', 'A category id, or "none" for uncategorized'),
          query('q', 'Text in the merchant or location'),
        ],
        responses: { 200: ok('One page', object({ data: list(ref('Transaction')), next_cursor: nullable(string) })), ...errors },
      },
      post: {
        operationId: 'addTransaction', summary: 'Add a manual expense, such as a cash purchase', parameters: [idempotency],
        requestBody: {
          required: true,
          ...json(object({
            amount: { ...number, exclusiveMinimum: 0 }, merchant: string, currency: { ...string, default: 'AED' },
            date: { ...string, description: 'Date or ISO 8601 time with time zone; now if left out' }, category_id: nullable({ type: 'integer' }),
          }, ['amount', 'merchant'])),
        },
        responses: { 201: ok('Created', ref('Transaction')), ...errors },
      },
    },
    '/v1/transactions/{id}': {
      get: { operationId: 'getTransaction', summary: 'Get one transaction', parameters: [id], responses: { 200: ok('Transaction', ref('Transaction')), ...errors } },
      patch: {
        operationId: 'setTransactionCategory', summary: 'Change the category of a transaction', parameters: [id, idempotency],
        requestBody: {
          required: true,
          ...json(object({
            category_id: { ...nullable({ type: 'integer' }), description: 'null removes the category' },
            apply_to_merchant: { type: 'boolean', default: false, description: 'Also use it for all past and future transactions of this merchant' },
          }, ['category_id'])),
        },
        responses: { 200: ok('Updated', ref('Transaction')), ...errors },
      },
    },
    '/v1/categories': { get: { operationId: 'listCategories', summary: 'List categories', responses: { 200: ok('Categories', object({ data: list(ref('Category')) })), ...errors } } },
    '/v1/budget': {
      get: { operationId: 'getBudget', summary: 'Budget, spending and what is safe to spend per day this billing cycle', responses: { 200: ok('Budget', ref('Budget')), ...errors } },
      patch: {
        operationId: 'setBudget', summary: 'Set the budget per billing cycle', parameters: [idempotency],
        requestBody: { required: true, ...json(object({ budget: { ...nullable(number), description: 'AED; null removes the budget' } }, ['budget'])) },
        responses: { 200: ok('Budget', ref('Budget')), ...errors },
      },
    },
    '/v1/summary': {
      get: {
        operationId: 'getSummary', summary: 'Totals by category and by day for a billing cycle or a date range',
        parameters: [
          query('cycles_ago', '0 is the current billing cycle (default), 1 the one before', { type: 'integer', minimum: 0 }),
          query('from', 'Date or ISO 8601 time; use together with "to" instead of cycles_ago'), query('to', 'Exclusive end'),
        ],
        responses: { 200: ok('Totals', ref('Summary')), ...errors },
      },
    },
  },
  components: {
    securitySchemes: { apiKey: { type: 'http', scheme: 'bearer', description: 'Key created in the ADCB Tracker app under Settings › Connect to Muse' } },
    responses: { Error: { description: 'Error', ...json(object({ error: object({ code: string, message: string }) })) } },
    schemas: {
      Me: object({
        user: object({ id: string, name: string }), app: string, scopes: list(string), last_synced_at: nullable(time),
        transaction_count: { type: 'integer' }, pending_changes: { type: 'integer' },
      }),
      Category: object({ id: { type: 'integer' }, name: string, icon: string }),
      Transaction: object({
        id: string, date: time, type: { enum: ['purchase', 'refund'] }, merchant: nullable(string), location: nullable(string),
        amount: { ...number, description: 'In "currency"; negative for refunds' }, currency: string, amount_aed: number,
        category: nullable(object({ id: { type: 'integer' }, name: string })), source: { enum: ['card', 'manual'] }, sync_status: { enum: ['synced', 'pending'] },
      }),
      Budget: object({
        currency: string, budget: nullable(number), cycle: object({ from: time, to: time, days_left_including_today: { type: 'integer' } }),
        spent: number, not_counted_categories: list(string), remaining: nullable(number), safe_to_spend_per_day: nullable(number),
      }),
      Summary: object({
        from: time, to: time, currency: string, total: number, transaction_count: { type: 'integer' },
        by_category: list(object({ category: nullable(object({ id: { type: 'integer' }, name: string })), total: number, transaction_count: { type: 'integer' } })),
        by_day: list(object({ date: { type: 'string', format: 'date' }, total: number, transaction_count: { type: 'integer' } })),
      }),
    },
  },
})
