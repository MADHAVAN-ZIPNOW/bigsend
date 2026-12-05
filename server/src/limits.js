// Rate limits, quotas and cost counters. Pure logic with an injectable clock so it can be tested.
export class TokenBucket {
  constructor(capacity, refillPerMs, now = Date.now) { this.cap = capacity; this.rate = refillPerMs; this.now = now; this.m = new Map(); }
  take(key, n = 1) {
    const t = this.now(); const b = this.m.get(key) ?? { tokens: this.cap, t };
    b.tokens = Math.min(this.cap, b.tokens + (t - b.t) * this.rate); b.t = t;
    const ok = b.tokens >= n; if (ok) b.tokens -= n; this.m.set(key, b);
    if (this.m.size > 50000) this.#trim();
    return ok;
  }
  #trim() { const t = this.now(); for (const [k, b] of this.m) if (t - b.t > 3600_000) this.m.delete(k); }
}

/** Counts something per UTC day per key (relay bytes, credentials issued). */
export class DailyCounter {
  constructor(now = Date.now) { this.now = now; this.day = this.#d(); this.m = new Map(); this.total = 0; }
  #d() { return Math.floor(this.now() / 86400_000); }
  #roll() { const d = this.#d(); if (d !== this.day) { this.day = d; this.m.clear(); this.total = 0; } }
  get(key) { this.#roll(); return this.m.get(key) ?? 0; }
  add(key, n) { this.#roll(); this.m.set(key, (this.m.get(key) ?? 0) + n); this.total += n; return this.m.get(key); }
  secondsToReset() { return Math.ceil(((this.day + 1) * 86400_000 - this.now()) / 1000); }
}

/** Compares a usage figure with its ceiling and says ok / warn / refuse. Alerts are written once per level change. */
export class CostGuard {
  constructor(limits, log = () => {}) { this.l = limits.alerts; this.log = log; this.last = new Map(); }
  level(name, used, ceiling) {
    const f = ceiling > 0 ? used / ceiling : 0;
    const lv = f >= this.l.refuseAt ? 'refuse' : f >= this.l.warnAt ? 'warn' : 'ok';
    if (this.last.get(name) !== lv) { this.last.set(name, lv); if (lv !== 'ok') this.log(`COST ${lv.toUpperCase()}: ${name} at ${(f * 100).toFixed(0)}% of its free-tier ceiling`); }
    return lv;
  }
}

export const human = (b) => b >= 2 ** 30 ? (b / 2 ** 30).toFixed(1) + ' GB' : b >= 2 ** 20 ? (b / 2 ** 20).toFixed(0) + ' MB' : b + ' B';
export const hoursFromSeconds = (s) => (s / 3600).toFixed(1);
