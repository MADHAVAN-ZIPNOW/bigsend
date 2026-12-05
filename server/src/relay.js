// TURN credentials (coturn "use-auth-secret" scheme) with a per-device daily budget and a visible usage counter.
import { createHmac, randomBytes } from 'node:crypto';
import { DailyCounter, human, hoursFromSeconds, CostGuard } from './limits.js';

export class Relay {
  constructor(limits, { turnUrls = [], secret = '' } = {}, now = Date.now, log = () => {}) {
    this.l = limits.relay; this.urls = turnUrls; this.secret = secret; this.now = now;
    this.creds = new DailyCounter(now); this.bytes = new DailyCounter(now); this.guard = new CostGuard(limits, log);
  }
  credentials(dev) {
    if (!this.secret || !this.urls.length) return { status: 501, error: 'The relay is not set up on this server.' };
    if (this.guard.level('relay-total', this.bytes.total, this.l.totalBytesPerDayCeiling) === 'refuse')
      return { status: 503, error: 'The free relay is busy for today. Try again tomorrow, or use a nearby connection.' };
    if (this.bytes.get(dev) >= this.l.perDeviceBytesPerDay) return this.#used(dev);
    if (this.creds.get(dev) >= this.l.credentialsPerDevicePerDay) return { status: 429, error: 'Too many relay sessions today. Try again tomorrow.' };
    this.creds.add(dev, 1);
    const user = `${Math.floor(this.now() / 1000) + this.l.credentialTtlSeconds}:${randomBytes(6).toString('hex')}`;
    return { status: 200, body: { urls: this.urls, username: user, credential: createHmac('sha1', this.secret).update(user).digest('base64'), ttl: this.l.credentialTtlSeconds, ...this.usage(dev) } };
  }
  /** The app reports the bytes it sent through the relay. This is advisory (the server cannot see inside TURN) but it drives the visible counter and the daily cap. */
  report(dev, n) { if (!Number.isInteger(n) || n < 0 || n > 2 ** 36) return { status: 400, error: 'Bad number.' }; this.bytes.add(dev, n); return { status: 200, body: this.usage(dev) }; }
  usage(dev) { return { relayBytesToday: this.bytes.get(dev), relayLimitBytes: this.l.perDeviceBytesPerDay, resetsInHours: Number(hoursFromSeconds(this.bytes.secondsToReset())) }; }
  #used(dev) { return { status: 429, error: `You have used today's free relay data (${human(this.l.perDeviceBytesPerDay)}). It resets in ${hoursFromSeconds(this.bytes.secondsToReset())} hours. Nearby and direct transfers are not limited.`, body: this.usage(dev) }; }
}
