import test from 'node:test'; import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync } from 'node:fs'; import { tmpdir } from 'node:os'; import path from 'node:path';
import { buildServer } from '../../server/src/main.js';
import { Helper, upload, download, newKey } from '../bscore.js';

const limits = JSON.parse(readFileSync(new URL('../../server/limits.json', import.meta.url), 'utf8'));
async function withServer(fn) {
  const { server } = buildServer({ limits, dataDir: mkdtempSync(path.join(tmpdir(), 'bs-')), log: () => {} });
  await new Promise((r) => server.listen(0, r)); const base = `http://127.0.0.1:${server.address().port}`;
  try { await fn(base); } finally { server.close(); server.closeAllConnections?.(); }
}
const rand = (n) => { const b = new Uint8Array(n); for (let i = 0; i < n; i += 65536) crypto.getRandomValues(b.subarray(i, Math.min(n, i + 65536))); return b; };
const tok = () => newKey();

test('round trip over several parts, resume skips stored parts', async () => withServer(async (base) => {
  const h = new Helper(base, tok()); const data = rand(5 * 1024 * 1024 + 123); const file = new File([data], 'a b.bin');
  const r = await upload(h, file, { partSize: 1024 * 1024 });
  const got = await download(new Helper(base, tok()), r.id, r.key);
  assert.equal(got.name, 'a b.bin'); assert.deepEqual(new Uint8Array(await got.blob.arrayBuffer()), data);
  let puts = 0; const counting = new Helper(base, h.token, (u, o) => { if (o.method === 'PUT') puts++; return fetch(u, o); });
  await upload(counting, file, { partSize: 1024 * 1024, resume: r }); assert.equal(puts, 0, 'nothing re-sent');
}));

test('wrong key and tampered part are refused', async () => withServer(async (base) => {
  const h = new Helper(base, tok()); const file = new File([rand(3 * 1024 * 1024)], 'x.bin');
  const r = await upload(h, file, { partSize: 1024 * 1024 });
  await assert.rejects(download(h, r.id, newKey()), /can't be opened with that key/);
  const evil = new Helper(base, h.token, async (u, o) => { const res = await fetch(u, o); if (o.method === 'GET' && u.endsWith('/parts/1')) { const b = new Uint8Array(await res.arrayBuffer()); b[20] ^= 1; return new Response(b, { status: 200 }); } return res; });
  await assert.rejects(download(evil, r.id, r.key), /damaged/);
}));

test('CORS preflight is answered', async () => withServer(async (base) => {
  const r = await fetch(base + '/v1/files', { method: 'OPTIONS', headers: { origin: 'https://x.test', 'access-control-request-method': 'POST', 'access-control-request-headers': 'x-device' } });
  assert.equal(r.status, 204); assert.match(r.headers.get('access-control-allow-headers'), /x-device/);
}));
