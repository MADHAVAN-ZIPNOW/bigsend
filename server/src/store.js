// Store and forward: the sender uploads END-TO-END ENCRYPTED parts, the receiver downloads them whenever they are online.
// The server holds ciphertext only (keys never reach it), enforces quotas, expires files and takes down on report.
import { randomBytes, createHash } from 'node:crypto';
import { promises as fs } from 'node:fs';
import path from 'node:path';
import { human, hoursFromSeconds, CostGuard } from './limits.js';

export class LocalBackend {
  constructor(dir) { this.dir = dir; }
  async put(key, buf) { const p = path.join(this.dir, key); await fs.mkdir(path.dirname(p), { recursive: true }); await fs.writeFile(p, buf); }
  async get(key) { try { return await fs.readFile(path.join(this.dir, key)); } catch { return null; } }
  async del(key) { try { await fs.rm(path.join(this.dir, key), { force: true, recursive: true }); } catch { /* ignore */ } }
}

const idOk = (s) => /^[0-9a-f]{32}$/.test(s ?? '');
const devHash = (tok) => createHash('sha256').update('bigsend-device|' + tok).digest('hex').slice(0, 32);

export class FileStore {
  constructor(limits, backend, now = Date.now, log = () => {}) {
    this.l = limits.storage; this.backend = backend; this.now = now; this.log = log; this.guard = new CostGuard(limits, log);
    this.files = new Map();          // id -> meta
  }
  deviceOf(token) { if (typeof token !== 'string' || token.length < 16 || token.length > 128) return null; return devHash(token); }
  stored(dev) { let n = 0; for (const f of this.files.values()) if (!dev || f.owner === dev) n += f.size; return n; }
  inProgress(dev) { let n = 0; for (const f of this.files.values()) if (f.owner === dev && !f.complete) n++; return n; }

  async create(token, { size, parts }) {
    await this.sweep(); const dev = this.deviceOf(token); if (!dev) return { status: 401, error: 'Missing device token.' };
    if (!Number.isInteger(size) || size < 1 || !Number.isInteger(parts) || parts < 1) return { status: 400, error: 'Bad file description.' };
    if (size > this.l.maxFileBytes) return { status: 413, error: `This file is bigger than the free limit of ${human(this.l.maxFileBytes)} per file.` };
    if (parts > this.l.maxPartsPerFile) return { status: 413, error: 'Too many parts.' };
    if (this.stored(dev) + size > this.l.perDeviceBytes) return { status: 429, error: `You have ${human(this.stored(dev))} stored here already; the free limit is ${human(this.l.perDeviceBytes)}. Files are removed after ${this.l.expiryHours} hours, or delete one to make room.` };
    if (this.inProgress(dev) >= this.l.maxUploadsInProgress) return { status: 429, error: 'Finish or cancel one of your uploads first.' };
    const lv = this.guard.level('storage-total', this.stored() + size, this.l.totalBytesCeiling);
    if (lv === 'refuse') return { status: 503, error: 'Temporary storage is nearly full right now. Try again later, or use a nearby or direct connection (those are unlimited).' };
    const id = randomBytes(16).toString('hex'); const t = this.now();
    const f = { id, owner: dev, size, parts, got: [], complete: false, created: t, expires: t + this.l.expiryHours * 3600_000, reports: 0 };
    this.files.set(id, f);
    return { status: 200, body: { id, expiresAt: f.expires, expiresInHours: this.l.expiryHours } };
  }
  async putPart(token, id, n, buf, sha256hex) {
    const f = this.files.get(id); const dev = this.deviceOf(token);
    if (!idOk(id) || !f) return { status: 404, error: 'Unknown or expired file.' };
    if (f.owner !== dev) return { status: 403, error: 'Only the sender can upload parts.' };
    if (!Number.isInteger(n) || n < 0 || n >= f.parts) return { status: 400, error: 'Bad part number.' };
    if (buf.length > this.l.maxPartBytes + 64) return { status: 413, error: 'Part too large.' };
    if (sha256hex && createHash('sha256').update(buf).digest('hex') !== sha256hex) return { status: 422, error: 'The part arrived damaged. Send it again.' };
    await this.backend.put(`files/${id}/${n}`, buf); if (!f.got.includes(n)) f.got.push(n);
    return { status: 200, body: { have: f.got.length } };
  }
  async complete(token, id) {
    const f = this.files.get(id); if (!f) return { status: 404, error: 'Unknown or expired file.' };
    if (f.owner !== this.deviceOf(token)) return { status: 403, error: 'Only the sender can finish the upload.' };
    if (f.got.length !== f.parts) return { status: 409, error: 'Some parts are missing.', body: { missing: [...Array(f.parts).keys()].filter((i) => !f.got.includes(i)) } };
    f.complete = true; return { status: 200, body: { ok: true } };
  }
  meta(id) {
    const f = this.files.get(id); if (!idOk(id) || !f || this.now() > f.expires) return { status: 404, error: 'This file has expired or was removed.' };
    return { status: 200, body: { id, size: f.size, parts: f.parts, complete: f.complete, have: f.got.slice().sort((a, b) => a - b), expiresAt: f.expires } };
  }
  async getPart(id, n) {
    const f = this.files.get(id); if (!idOk(id) || !f || this.now() > f.expires) return { status: 404, error: 'This file has expired or was removed.' };
    if (!Number.isInteger(n) || !f.got.includes(n)) return { status: 404, error: 'That part is not uploaded yet.' };
    const b = await this.backend.get(`files/${id}/${n}`); return b ? { status: 200, bytes: b } : { status: 404, error: 'That part is gone.' };
  }
  async remove(id, token) {
    const f = this.files.get(id); if (!f) return { status: 404, error: 'Unknown file.' };
    if (token !== undefined && f.owner !== this.deviceOf(token)) return { status: 403, error: 'Only the sender can delete it.' };
    await this.#delete(f); return { status: 200, body: {} };
  }
  async report(id) {
    const f = this.files.get(id); if (!f) return { status: 404, error: 'Unknown file.' };
    f.reports++; this.log(`REPORT file=${id} count=${f.reports}`);
    if (f.reports >= 3) { await this.#delete(f); this.log(`TAKEDOWN file=${id} (3 reports)`); }
    return { status: 200, body: { thanks: true } };
  }
  async #delete(f) { this.files.delete(f.id); for (let i = 0; i < f.parts; i++) await this.backend.del(`files/${f.id}/${i}`); await this.backend.del(`files/${f.id}`); }
  /** Deletes expired files and uploads abandoned for 6 hours. */
  async sweep() {
    const t = this.now(); let n = 0;
    for (const f of [...this.files.values()]) if (t > f.expires || (!f.complete && t - f.created > 6 * 3600_000)) { await this.#delete(f); n++; }
    return n;
  }
  usage(token) { const dev = this.deviceOf(token); if (!dev) return { status: 401, error: 'Missing device token.' };
    return { status: 200, body: { storedBytes: this.stored(dev), limitBytes: this.l.perDeviceBytes, files: [...this.files.values()].filter((f) => f.owner === dev).length, expiresHours: this.l.expiryHours } }; }
}
