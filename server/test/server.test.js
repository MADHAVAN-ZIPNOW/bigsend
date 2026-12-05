import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { createHash } from 'node:crypto';
import { buildServer } from '../src/main.js';
import { presign } from '../src/sigv4.js';
import { TokenBucket, DailyCounter } from '../src/limits.js';

const base = JSON.parse(readFileSync(new URL('../limits.json', import.meta.url), 'utf8'));
const clone = (o) => JSON.parse(JSON.stringify(o));
const TOK = 'a'.repeat(32), TOK2 = 'b'.repeat(32);

async function up(over = {}, turn = {}) {
  const limits = clone(base); for (const [k, v] of Object.entries(over)) Object.assign(limits[k], v);
  let t = Date.UTC(2026, 11, 4, 12); const clock = { now: () => t, adv: (ms) => { t += ms; } };
  const s = buildServer({ limits, dataDir: mkdtempSync(path.join(tmpdir(), 'bs-')), turn, now: clock.now, log: () => {} });
  await new Promise((r) => s.server.listen(0, '127.0.0.1', r));
  const url = `http://127.0.0.1:${s.server.address().port}`;
  const call = async (method, p, { body, tok, headers = {}, raw } = {}) => {
    const r = await fetch(url + p, { method, headers: { ...(tok ? { 'x-device': tok } : {}), ...headers, ...(body && !raw ? { 'content-type': 'application/json' } : {}) }, body: raw ?? (body ? JSON.stringify(body) : undefined) });
    const ct = r.headers.get('content-type') ?? ''; return { status: r.status, json: ct.includes('json') ? await r.json() : null, bytes: ct.includes('octet') ? Buffer.from(await r.arrayBuffer()) : null };
  };
  return { ...s, call, clock, close: () => new Promise((r) => { s.server.closeAllConnections?.(); s.server.close(r); }) };
}

test('sigv4 presign matches the AWS documentation example', () => {
  const u = presign({ method: 'GET', host: 'examplebucket.s3.amazonaws.com', path: '/test.txt', accessKey: 'AKIAIOSFODNN7EXAMPLE', secretKey: 'wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY', region: 'us-east-1', expires: 86400, now: new Date('2013-05-24T00:00:00Z') });
  assert.match(u, /X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404$/);
});

test('token bucket refills and daily counter rolls over', () => {
  let t = 0; const b = new TokenBucket(2, 1 / 1000, () => t);
  assert.ok(b.take('k')); assert.ok(b.take('k')); assert.ok(!b.take('k')); t += 1000; assert.ok(b.take('k')); assert.ok(!b.take('k'));
  const d = new DailyCounter(() => t); d.add('x', 5); assert.equal(d.get('x'), 5); t += 86400_000; assert.equal(d.get('x'), 0);
});

test('signalling: two devices exchange opaque messages through a code id; expiry; size and rate limits', async () => {
  const s = await up({ signalling: { perIpPerHour: 1000 } });
  const c = await s.call('POST', '/v1/sessions', { body: { rid: 'K7QM' } }); assert.equal(c.status, 200); const sid = c.json.sid;
  assert.deepEqual((await s.call('GET', '/v1/sessions?rid=K7QM')).json.sids, [sid]);
  assert.equal((await s.call('POST', `/v1/sessions/${sid}/msgs`, { body: { from: 'join', body: 'offer-blob' } })).status, 200);
  const m = await s.call('GET', `/v1/sessions/${sid}/msgs?for=host&after=-1`); assert.equal(m.json.msgs[0].body, 'offer-blob');
  assert.equal((await s.call('GET', `/v1/sessions/${sid}/msgs?for=join&after=-1`)).json.msgs.length, 0, 'a device never gets its own messages back');
  assert.equal((await s.call('POST', `/v1/sessions/${sid}/msgs`, { body: { from: 'host', body: 'x'.repeat(5000) } })).status, 413);
  assert.equal((await s.call('POST', '/v1/sessions', { body: { rid: 'bad' } })).status, 400);
  s.clock.adv(11 * 60_000); assert.equal((await s.call('GET', `/v1/sessions/${sid}/msgs?for=host&after=-1`)).status, 404);
  await s.close();
});

test('signalling: long poll wakes when a message arrives', async () => {
  const s = await up({ signalling: { perIpPerHour: 1000 } });
  const sid = (await s.call('POST', '/v1/sessions', { body: { rid: 'AAAA' } })).json.sid;
  const waiting = s.call('GET', `/v1/sessions/${sid}/msgs?for=host&after=-1&wait=10`);
  setTimeout(() => s.call('POST', `/v1/sessions/${sid}/msgs`, { body: { from: 'join', body: 'hi' } }), 100);
  const r = await waiting; assert.equal(r.json.msgs[0].body, 'hi'); await s.close();
});

test('signalling: per-IP rate limit and per-code message cap give plain messages', async () => {
  const s = await up({ signalling: { perIpPerHour: 3, perCodeMaxMessages: 2 } });
  for (let i = 0; i < 3; i++) assert.equal((await s.call('GET', '/v1/sessions?rid=ZZZZ')).status, 200);
  const r = await s.call('GET', '/v1/sessions?rid=ZZZZ'); assert.equal(r.status, 429); assert.match(r.json.error, /Wait a little/);
  s.clock.adv(3600_000);
  const sid = (await s.call('POST', '/v1/sessions', { body: { rid: 'BBBB' } })).json.sid;
  for (let i = 0; i < 2; i++) await s.call('POST', `/v1/sessions/${sid}/msgs`, { body: { from: 'host', body: 'a' } });
  assert.equal((await s.call('POST', `/v1/sessions/${sid}/msgs`, { body: { from: 'host', body: 'a' } })).status, 429); await s.close();
});

async function upload(s, tok, parts) {
  const size = parts.reduce((n, p) => n + p.length, 0);
  const c = await s.call('POST', '/v1/files', { tok, body: { size, parts: parts.length } }); if (c.status !== 200) return c;
  for (let i = 0; i < parts.length; i++) { const r = await s.call('PUT', `/v1/files/${c.json.id}/parts/${i}`, { tok, raw: parts[i], headers: { 'x-part-sha256': createHash('sha256').update(parts[i]).digest('hex') } }); assert.equal(r.status, 200); }
  return { ...c, done: await s.call('POST', `/v1/files/${c.json.id}/complete`, { tok }) };
}

test('store and forward: upload, download on another device later, bytes identical; keys never involved', async () => {
  const s = await up(); const parts = [Buffer.from('hello '.repeat(1000)), Buffer.from('world'.repeat(500))];
  const u = await upload(s, TOK, parts); assert.equal(u.done.status, 200); const id = u.json.id;
  s.clock.adv(3 * 3600_000);                                       // receiver comes online hours later, on another network
  const meta = await s.call('GET', `/v1/files/${id}`); assert.equal(meta.json.complete, true); assert.equal(meta.json.parts, 2);
  for (let i = 0; i < 2; i++) assert.deepEqual((await s.call('GET', `/v1/files/${id}/parts/${i}`)).bytes, parts[i]);
  await s.close();
});

test('store and forward: damaged upload is refused; a missing part blocks completion and is listed', async () => {
  const s = await up(); const c = await s.call('POST', '/v1/files', { tok: TOK, body: { size: 10, parts: 2 } }); const id = c.json.id;
  const bad = await s.call('PUT', `/v1/files/${id}/parts/0`, { tok: TOK, raw: Buffer.from('abcde'), headers: { 'x-part-sha256': '00'.repeat(32) } }); assert.equal(bad.status, 422);
  await s.call('PUT', `/v1/files/${id}/parts/1`, { tok: TOK, raw: Buffer.from('fghij') });
  const done = await s.call('POST', `/v1/files/${id}/complete`, { tok: TOK }); assert.equal(done.status, 409); assert.deepEqual(done.json.missing, [0]);
  assert.equal((await s.call('PUT', `/v1/files/${id}/parts/1`, { tok: TOK2, raw: Buffer.from('x') })).status, 403, 'only the owner uploads');
  await s.close();
});

test('store and forward: files expire after 48 h and abandoned uploads after 6 h', async () => {
  const s = await up(); const a = await upload(s, TOK, [Buffer.from('a')]); const abandoned = await s.call('POST', '/v1/files', { tok: TOK, body: { size: 5, parts: 1 } });
  s.clock.adv(7 * 3600_000); assert.equal(await s.store.sweep(), 1); assert.equal((await s.call('GET', `/v1/files/${abandoned.json.id}`)).status, 404); assert.equal((await s.call('GET', `/v1/files/${a.json.id}`)).status, 200);
  s.clock.adv(42 * 3600_000); const gone = await s.call('GET', `/v1/files/${a.json.id}`); assert.equal(gone.status, 404); assert.match(gone.json.error, /expired/); await s.close();
});

test('quotas give clear messages: per file, per device, uploads in progress, total ceiling', async () => {
  const s = await up({ storage: { maxFileBytes: 1000, perDeviceBytes: 1500, maxUploadsInProgress: 2, totalBytesCeiling: 100000 } });
  const big = await s.call('POST', '/v1/files', { tok: TOK, body: { size: 2000, parts: 1 } }); assert.equal(big.status, 413); assert.match(big.json.error, /bigger than the free limit/);
  assert.equal((await upload(s, TOK, [Buffer.alloc(900)])).done.status, 200);
  const over = await s.call('POST', '/v1/files', { tok: TOK, body: { size: 900, parts: 1 } }); assert.equal(over.status, 429); assert.match(over.json.error, /stored here already/);
  assert.equal((await s.call('POST', '/v1/files', { tok: TOK2, body: { size: 100, parts: 1 } })).status, 200); assert.equal((await s.call('POST', '/v1/files', { tok: TOK2, body: { size: 100, parts: 1 } })).status, 200);
  const third = await s.call('POST', '/v1/files', { tok: TOK2, body: { size: 100, parts: 1 } }); assert.equal(third.status, 429); assert.match(third.json.error, /Finish or cancel/);
  assert.equal((await s.call('POST', '/v1/files', { body: { size: 1, parts: 1 } })).status, 401, 'device token required');
  await s.close();
});

test('total storage near its free-tier ceiling refuses new uploads and warns once (cost guard)', async () => {
  const logs = []; const limits = clone(base); limits.storage.totalBytesCeiling = 1000; limits.storage.perDeviceBytes = 10000;
  const s = buildServer({ limits, dataDir: mkdtempSync(path.join(tmpdir(), 'bs-')), log: (m) => logs.push(m) }); await new Promise((r) => s.server.listen(0, '127.0.0.1', r));
  const url = `http://127.0.0.1:${s.server.address().port}`; const post = (size) => fetch(url + '/v1/files', { method: 'POST', headers: { 'x-device': TOK, 'content-type': 'application/json' }, body: JSON.stringify({ size, parts: 1 }) });
  assert.equal((await post(100)).status, 200); const w = await post(650); assert.equal(w.status, 200);          // 75%: warn
  const r = await post(300); assert.equal(r.status, 503); assert.match((await r.json()).error, /nearly full/);   // 105%: refuse
  assert.ok(logs.some((l) => l.includes('COST WARN')) && logs.some((l) => l.includes('COST REFUSE'))); s.server.closeAllConnections?.(); await new Promise((x) => s.server.close(x));
});

test('abuse: three reports delete the file; the owner can delete; strangers cannot', async () => {
  const s = await up(); const id = (await upload(s, TOK, [Buffer.from('x')])).json.id;
  assert.equal((await s.call('DELETE', `/v1/files/${id}`, { tok: TOK2 })).status, 403);
  for (let i = 0; i < 3; i++) await s.call('POST', `/v1/files/${id}/report`); assert.equal((await s.call('GET', `/v1/files/${id}`)).status, 404);
  const id2 = (await upload(s, TOK, [Buffer.from('y')])).json.id; assert.equal((await s.call('DELETE', `/v1/files/${id2}`, { tok: TOK })).status, 200); assert.equal((await s.call('GET', `/v1/files/${id2}`)).status, 404);
  await s.close();
});

test('hostile input: path-like ids, bad numbers, huge bodies, bad json', async () => {
  const s = await up(); for (const p of ['/v1/files/..%2F..%2Fetc', '/v1/files/%00', '/v1/files/' + 'z'.repeat(40)]) assert.equal((await s.call('GET', p)).status, 404);
  const c = await s.call('POST', '/v1/files', { tok: TOK, body: { size: 5, parts: 1 } }); const id = c.json.id;
  for (const n of ['-1', '1.5', 'abc', '99999']) assert.equal((await s.call('PUT', `/v1/files/${id}/parts/${n}`, { tok: TOK, raw: Buffer.from('a') })).status, 400);
  assert.equal((await s.call('POST', '/v1/files', { tok: TOK, raw: '{bad json', headers: { 'content-type': 'application/json' } })).status, 400);
  assert.equal((await s.call('POST', '/v1/files', { tok: TOK, body: { size: 'big', parts: 1 } })).status, 400);
  assert.equal((await s.call('POST', '/v1/sessions', { raw: 'x'.repeat(10000) })).status, 413);
  assert.equal((await s.call('GET', '/v1/nothing')).status, 404); await s.close();
});

test('relay: credentials only when configured, per-device daily budget, visible counter, resets next day', async () => {
  const off = await up(); assert.equal((await off.call('POST', '/v1/turn', { tok: TOK })).status, 501); await off.close();
  const s = await up({ relay: { perDeviceBytesPerDay: 1000, credentialsPerDevicePerDay: 2 } }, { turnUrls: ['turn:turn.example:3478'], secret: 'shh' });
  const a = await s.call('POST', '/v1/turn', { tok: TOK }); assert.equal(a.status, 200); assert.deepEqual(a.json.urls, ['turn:turn.example:3478']);
  assert.ok(Number(a.json.username.split(':')[0]) > s.clock.now() / 1000); assert.ok(a.json.credential.length > 10);
  assert.equal((await s.call('POST', '/v1/turn', { tok: TOK })).status, 200); const c = await s.call('POST', '/v1/turn', { tok: TOK }); assert.equal(c.status, 429);
  s.clock.adv(86400_000);
  assert.equal((await s.call('POST', '/v1/relay-usage', { tok: TOK, body: { bytes: 1200 } })).json.relayBytesToday, 1200);
  const used = await s.call('POST', '/v1/turn', { tok: TOK }); assert.equal(used.status, 429); assert.match(used.json.error, /used today's free relay data/); assert.match(used.json.error, /resets in/);
  assert.equal((await s.call('POST', '/v1/turn', { tok: TOK2 })).status, 200, 'another device is not affected');
  assert.equal((await s.call('GET', '/v1/usage', { tok: TOK })).json.relayBytesToday, 1200);
  assert.equal((await s.call('POST', '/v1/relay-usage', { tok: TOK, body: { bytes: -5 } })).status, 400);
  s.clock.adv(86400_000); assert.equal((await s.call('POST', '/v1/turn', { tok: TOK })).status, 200); await s.close();
});
