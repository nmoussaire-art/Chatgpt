// Runs the API with in-memory storage: `node dev-server.js`. Also used by the Android MuseSyncTest.
import { createServer } from 'node:http'
import { createApp } from './lib/app.js'
import { memoryStore } from './lib/store.js'

const app = createApp({ store: memoryStore(), pairingCode: 'TEST-CODE', secret: 'dev-secret' })
createServer(async (req, res) => {
  const chunks = []
  for await (const c of req) chunks.push(c)
  const r = await app(new Request(`http://${req.headers.host}${req.url}`, {
    method: req.method, headers: req.headers, ...(chunks.length ? { body: Buffer.concat(chunks) } : {}),
  }))
  res.writeHead(r.status, Object.fromEntries(r.headers)).end(await r.text())
}).listen(process.env.PORT ?? 8787)
