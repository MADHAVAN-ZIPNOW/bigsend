// BigSend web core: same stored-file format as the apps (shared/.../cloud/StoreForward.kt).
// Parts are encrypted in the browser with ChaCha20-Poly1305; the key never goes to the helper.
import { chacha20poly1305, hkdf, sha256 } from './vendor.js';

const enc = new TextEncoder(), dec = new TextDecoder();
export const DEFAULT_PART = 16 * 1024 * 1024;
export const partCount = (size, partSize) => Math.ceil(size / partSize);

const hex = (b) => Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('');
const unhex = (s) => Uint8Array.from(s.match(/../g) ?? [], (h) => parseInt(h, 16));
const sha = async (b) => hex(new Uint8Array(await crypto.subtle.digest('SHA-256', b)));
const derive = (master, label) => hkdf(sha256, master, undefined, enc.encode(`bigsend/v1|${label}|v1|sender,receiver`), 32);

export function newKey() { return hex(crypto.getRandomValues(new Uint8Array(32))); }
export function parseKey(s) {
  const t = (s ?? '').trim().toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(t)) throw new Error("That share key isn't valid.");
  return unhex(t);
}

// AAD = "BSF1" + tag + int32 index + int32 total + int64 plainLen + int32 partSize + int64 size (big endian)
function aad(tag, index, total, plainLen, partSize, size) {
  const t = enc.encode(tag), out = new Uint8Array(4 + t.length + 4 + 4 + 8 + 4 + 8), v = new DataView(out.buffer);
  out.set(enc.encode('BSF1'), 0); out.set(t, 4); let o = 4 + t.length;
  v.setInt32(o, index); v.setInt32(o + 4, total); v.setBigInt64(o + 8, BigInt(plainLen)); v.setInt32(o + 16, partSize); v.setBigInt64(o + 20, BigInt(size));
  return out;
}
const nonceOf = (index, rnd) => { const n = new Uint8Array(12); new DataView(n.buffer).setInt32(0, index); n.set(rnd, 4); return n; };
function seal(key, tag, index, total, plain, partSize, size, aadLen = plain.length) {
  const rnd = crypto.getRandomValues(new Uint8Array(8));
  const ct = chacha20poly1305(key, nonceOf(index, rnd), aad(tag, index, total, aadLen, partSize, size)).encrypt(plain);
  const out = new Uint8Array(8 + ct.length); out.set(rnd); out.set(ct, 8); return out;
}
function open(key, tag, index, total, plainLen, partSize, size, blob) {
  if (blob.length < 24) throw new Error('stored part too short');
  return chacha20poly1305(key, nonceOf(index, blob.subarray(0, 8)), aad(tag, index, total, plainLen, partSize, size)).decrypt(blob.subarray(8));
}

export class Helper {
  constructor(base, token, fetchFn = (...a) => fetch(...a)) { this.base = base.replace(/\/$/, ''); this.token = token; this.f = fetchFn; }
  async call(method, path, body, headers = {}) {
    const h = { 'x-device': this.token, ...headers };
    if (body && !(body instanceof Uint8Array)) { body = JSON.stringify(body); h['content-type'] = 'application/json'; }
    let r;
    try { r = await this.f(this.base + path, { method, headers: h, body }); } catch { throw new Error("Can't reach the BigSend helper. Check your internet and try again."); }
    if (!r.ok) { let m = ''; try { m = (await r.json()).error; } catch { /* ignore */ } throw new Error(m || `The helper answered ${r.status}.`); }
    return r;
  }
  async json(method, path, body) { return (await this.call(method, path, body)).json(); }
}

/** Encrypts and uploads [file] (a Blob/File). Returns { id, key, link }. [resume] = { id, key } continues an earlier upload. */
export async function upload(helper, file, { name = file.name, partSize = DEFAULT_PART, resume = null, onProgress = () => {}, onCreated = () => {}, signal } = {}) {
  const size = file.size; if (size < 1) throw new Error('Nothing to send: the file is empty.');
  const n = partCount(size, partSize), total = n + 1;
  const hashes = [];
  // One pass over the file: per-part hashes and the streaming whole-file hash.
  const wholeHasher = sha256.create();
  for (let i = 0; i < n; i++) {
    const buf = new Uint8Array(await file.slice(i * partSize, Math.min(size, (i + 1) * partSize)).arrayBuffer());
    hashes.push(await sha(buf)); wholeHasher.update(buf);
  }
  const manifest = { name, size, partSize, parts: hashes, sha256: hex(wholeHasher.digest()) };
  let id, keyHex;
  if (resume) { id = resume.id; keyHex = resume.key; } else { id = (await helper.json('POST', '/v1/files', { size: size + total * 64, parts: total })).id; keyHex = newKey(); onCreated({ id, key: keyHex }); }
  const key = parseKey(keyHex), pk = derive(key, 'store-part'), mk = derive(key, 'store-manifest');
  let have = new Set(); try { have = new Set((await helper.json('GET', `/v1/files/${id}`)).have); } catch (e) { if (resume) throw e; }
  let stored = 0;
  for (let i = 0; i < n; i++) {
    if (signal?.aborted) throw new Error('Cancelled.');
    const len = Math.min(partSize, size - i * partSize);
    if (have.has(i)) { stored += len; onProgress(stored, size); continue; }
    const plain = new Uint8Array(await file.slice(i * partSize, i * partSize + len).arrayBuffer());
    if (await sha(plain) !== hashes[i]) throw new Error('The file changed while sending. Start the send again.');
    const blob = seal(pk, 'part', i, total, plain, partSize, size);
    await helper.call('PUT', `/v1/files/${id}/parts/${i}`, blob, { 'x-part-sha256': await sha(blob) });
    stored += len; onProgress(stored, size);
  }
  if (!have.has(n)) {
    const mf = enc.encode(JSON.stringify(manifest)), blob = seal(mk, 'manifest', n, total, mf, 0, 0, 0);
    await helper.call('PUT', `/v1/files/${id}/parts/${n}`, blob, { 'x-part-sha256': await sha(blob) });
  }
  await helper.json('POST', `/v1/files/${id}/complete`);
  return { id, key: keyHex };
}

/** Downloads, checks every part and the whole file, returns { name, blob }. */
export async function download(helper, id, keyHex, { onProgress = () => {}, signal } = {}) {
  const meta = await helper.json('GET', `/v1/files/${id}`);
  if (!meta.complete) throw new Error("The sender hasn't finished uploading yet. Try again in a little while.");
  const total = meta.parts, n = total - 1; if (total < 2) throw new Error('bad file');
  const key = parseKey(keyHex), pk = derive(key, 'store-part'), mk = derive(key, 'store-manifest');
  const get = async (i) => new Uint8Array(await (await helper.call('GET', `/v1/files/${id}/parts/${i}`)).arrayBuffer());
  let m;
  try { m = JSON.parse(dec.decode(open(mk, 'manifest', n, total, 0, 0, 0, await get(n)))); }
  catch { throw new Error("This file can't be opened with that key. Check the share key, or the stored file was altered."); }
  if (m.parts.length !== n || partCount(m.size, m.partSize) !== n) throw new Error('manifest does not match the stored file');
  const pieces = [], whole = sha256.create(); let got = 0;
  for (let i = 0; i < n; i++) {
    if (signal?.aborted) throw new Error('Cancelled.');
    const len = Math.min(m.partSize, m.size - i * m.partSize); let plain = null;
    for (let t = 0; t < 2 && !plain; t++) {
      try { const p = open(pk, 'part', i, total, len, m.partSize, m.size, await get(i)); if (p.length === len && await sha(p) === m.parts[i]) plain = p; } catch { /* retry once */ }
    }
    if (!plain) throw new Error(`Part ${i + 1} of ${n} was damaged in storage. Ask the sender to send it again.`);
    whole.update(plain); pieces.push(plain); got += len; onProgress(got, m.size);
  }
  if (hex(whole.digest()) !== m.sha256) throw new Error("The finished file didn't match what the sender hashed. It was not saved; please try again.");
  return { name: m.name, blob: new Blob(pieces) };
}

export const safeName = (s) => (s || 'file').replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_').replace(/^\.+/, '_').slice(0, 120) || 'file';
