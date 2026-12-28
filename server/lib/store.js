import { BlobPreconditionFailedError, del, get, put } from '@vercel/blob'

const PATH = 'state.json'
const MAX_ATTEMPTS = 6

/**
 * One private JSON document holding the phone's snapshot, Muse's queued changes and key hashes.
 * Writes are conditional on the version that was read, so concurrent requests never lose data.
 */
export function blobStore() {
  async function read() {
    // useCache: false: the CDN could otherwise serve a copy up to a minute old.
    // identity: a compressed response carries a weak ETag (W/"…"), which conditional writes reject.
    const res = await get(PATH, { access: 'private', useCache: false, headers: { 'accept-encoding': 'identity' } })
    if (!res) return { state: null, etag: null }
    return { state: await new Response(res.stream).json(), etag: res.blob.etag.replace(/^W\//, '') }
  }
  return {
    read: async () => (await read()).state,
    /** `change` returns the new state, or undefined to leave it as it is. */
    async update(change) {
      for (let attempt = 1; ; attempt++) {
        const { state, etag } = await read()
        const next = await change(state)
        if (next === undefined) return
        try {
          await put(PATH, JSON.stringify(next), {
            access: 'private', contentType: 'application/json', addRandomSuffix: false,
            ...(etag ? { allowOverwrite: true, ifMatch: etag } : { allowOverwrite: false }),
          })
          return
        } catch (e) {
          const conflict = e instanceof BlobPreconditionFailedError || (!etag && /already exists/i.test(e.message))
          if (!conflict || attempt === MAX_ATTEMPTS) throw e
          await new Promise((r) => setTimeout(r, 40 * attempt + Math.random() * 60))
        }
      }
    },
    clear: () => del(PATH),
  }
}

export function memoryStore() {
  let json = null
  const read = async () => (json ? JSON.parse(json) : null)
  return {
    read,
    async update(change) {
      const next = await change(await read())
      if (next !== undefined) json = JSON.stringify(next)
    },
    async clear() { json = null },
  }
}
