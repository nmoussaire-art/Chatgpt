import { createApp } from '../lib/app.js'
import { blobStore } from '../lib/store.js'

const app = createApp({ store: blobStore(), pairingCode: process.env.PAIRING_CODE, secret: process.env.KEY_SECRET })

export default { fetch: app }
