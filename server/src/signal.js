// Signalling: introduces two devices that share a one-time code. It carries opaque messages (SDP / ICE blobs) and nothing else.
// It never sees file data or keys. Security does not depend on this server: the J-PAKE exchange inside the connection
// proves both sides know the code, so a lying server can at worst stop a connection, not read or change a transfer.
import { randomBytes } from 'node:crypto';
import { TokenBucket } from './limits.js';

export class Signalling {
  constructor(limits, now = Date.now) {
    this.l = limits.signalling; this.now = now; this.byRid = new Map(); this.bySid = new Map();
    this.ip = new TokenBucket(this.l.perIpPerHour, this.l.perIpPerHour / 3600_000, now);
    this.waiters = new Map();
  }
  #expire() { const t = this.now(); for (const [sid, s] of this.bySid) if (t > s.expires) this.#drop(sid); }
  #drop(sid) { const s = this.bySid.get(sid); if (!s) return; this.bySid.delete(sid); const a = this.byRid.get(s.rid); if (a) { a.delete(sid); if (!a.size) this.byRid.delete(s.rid); } for (const w of this.waiters.get(sid) ?? []) w([]); this.waiters.delete(sid); }
  #ratelimit(ip) { if (!this.ip.take(ip)) return { status: 429, error: 'Too many tries from this network. Wait a little and try again.' }; return null; }

  create(ip, rid) {
    this.#expire(); const rl = this.#ratelimit(ip); if (rl) return rl;
    if (!/^[A-Z0-9]{4}$/.test(rid ?? '')) return { status: 400, error: 'Bad code id.' };
    if (this.bySid.size >= this.l.maxCodes) return { status: 503, error: 'The introduction service is busy. Try again in a minute, or use a nearby connection.' };
    const set = this.byRid.get(rid) ?? new Map(); if (set.size >= 8) return { status: 409, error: 'Too many codes with this id right now. Make a new code.' };
    const sid = randomBytes(16).toString('hex');
    const s = { sid, rid, expires: this.now() + this.l.codeLifetimeMinutes * 60_000, msgs: [], count: 0 };
    set.set(sid, s); this.byRid.set(rid, set); this.bySid.set(sid, s);
    return { status: 200, body: { sid, expiresInSeconds: this.l.codeLifetimeMinutes * 60 } };
  }
  list(ip, rid) {
    this.#expire(); const rl = this.#ratelimit(ip); if (rl) return rl;
    return { status: 200, body: { sids: [...(this.byRid.get(rid)?.keys() ?? [])] } };
  }
  post(ip, sid, from, body) {
    this.#expire(); const rl = this.#ratelimit(ip); if (rl) return rl;
    const s = this.bySid.get(sid); if (!s) return { status: 404, error: 'That code has expired.' };
    if (from !== 'host' && from !== 'join') return { status: 400, error: 'Bad sender.' };
    if (typeof body !== 'string' || body.length > this.l.maxBodyBytes) return { status: 413, error: 'Message too large.' };
    if (s.count >= this.l.perCodeMaxMessages) return { status: 429, error: 'Too many messages for this code. Make a new code.' };
    s.count++; s.msgs.push({ n: s.msgs.length, from, body });
    for (const w of this.waiters.get(sid) ?? []) w(null); this.waiters.set(sid, []);
    return { status: 200, body: { n: s.msgs.length - 1 } };
  }
  /** Messages for [forWho] after index [after]; waits up to [waitMs] when there are none (long poll). */
  async get(ip, sid, forWho, after, waitMs) {
    this.#expire(); const rl = this.#ratelimit(ip); if (rl) return rl;
    const s = this.bySid.get(sid); if (!s) return { status: 404, error: 'That code has expired.' };
    const pick = () => s.msgs.filter((m) => m.n > after && m.from !== forWho);
    let r = pick();
    if (!r.length && waitMs > 0) { await new Promise((res) => { const t = setTimeout(res, Math.min(waitMs, 25_000)); const w = () => { clearTimeout(t); res(); }; (this.waiters.get(sid) ?? this.waiters.set(sid, []).get(sid)).push(w); }); r = pick(); }
    return { status: 200, body: { msgs: r } };
  }
  close(sid) { this.#drop(sid); return { status: 200, body: {} }; }
}
