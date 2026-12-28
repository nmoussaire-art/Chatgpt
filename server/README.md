# ADCB Tracker API

REST API that lets the Muse agent read one person's spending and queue safe changes. Runs on Vercel; the
contract is at `/openapi.json`.

- The phone uploads a snapshot (`/device/sync`) and applies the changes Muse queued. It stays the source of truth.
- State is one private Vercel Blob, `state.json`. API keys are stored as SHA-256 hashes.
- Nothing can be deleted through `/v1`.
- `/dashboard` is a view-only web page (used by Dot in ChatGPT). Sign in with a one-time code from the app; the
  session cookie is stored hashed, lasts 180 days and is revoked from the app. It is not accepted by `/v1` or `/device`.

Environment: `BLOB_READ_WRITE_TOKEN`, `PAIRING_CODE` (typed into the app once), `KEY_SECRET` (random; changing it
invalidates all keys).

`npm test` runs the tests. `node dev-server.js` starts it locally with in-memory data; the Android `MuseSyncTest` uses that.
