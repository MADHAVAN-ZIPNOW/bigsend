import http from 'node:http';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { Signalling } from './signal.js';
import { FileStore, LocalBackend } from './store.js';
import { Relay } from './relay.js';

export function buildServer({ limits, dataDir, turn, now = Date.now, log = (m) => console.log(new Date().toISOString(), m) } = {}) {
  const signalling = new Signalling(limits, now); const store = new FileStore(limits, new LocalBackend(dataDir), now, log);
  const relay = new Relay(limits, turn, now, log);
  const send = (res, r) => { if (r.bytes) { res.writeHead(r.status, { 'content-type': 'application/octet-stream', 'content-length': r.bytes.length }); return res.end(r.bytes); }
    res.writeHead(r.status, { 'content-type': 'application/json' }); res.end(JSON.stringify(r.status >= 400 ? { error: r.error, ...(r.body ?? {}) } : r.body ?? {})); };
  // Over-size bodies are drained and discarded (not destroyed), so the client receives the 413 answer instead of a reset connection.
  const readBody = (req, max) => new Promise((ok, bad) => { const c = []; let n = 0; let big = false; req.on('data', (d) => { n += d.length; if (n > max) big = true; else if (!big) c.push(d); }); req.on('end', () => big ? bad(Object.assign(new Error('big'), { status: 413 })) : ok(Buffer.concat(c))); req.on('error', bad); });
  const json = async (req, max = limits.signalling.maxBodyBytes) => { const b = await readBody(req, max); try { return b.length ? JSON.parse(b.toString()) : {}; } catch { throw Object.assign(new Error('bad json'), { status: 400 }); } };

  const server = http.createServer(async (req, res) => {
    const ip = (req.headers['x-forwarded-for'] ?? req.socket.remoteAddress ?? '').toString().split(',')[0].trim();
    const u = new URL(req.url, 'http://x'); const p = u.pathname.split('/').filter(Boolean); const tok = req.headers['x-device'];
    // The web app (another origin) calls this API from the browser: allow it. No cookies are used, so '*' is safe; access is by device token and unguessable file ids.
    res.setHeader('access-control-allow-origin', '*'); res.setHeader('access-control-allow-headers', 'x-device, x-part-sha256, content-type'); res.setHeader('access-control-allow-methods', 'GET, POST, PUT, DELETE, OPTIONS'); res.setHeader('access-control-max-age', '86400');
    if (req.method === 'OPTIONS') { res.writeHead(204); return res.end(); }
    try {
      if (req.method === 'GET' && u.pathname === '/health') return send(res, { status: 200, body: { ok: true } });
      if (p[0] !== 'v1') return send(res, { status: 404, error: 'Not found' });
      if (p[1] === 'sessions') {
        if (req.method === 'POST' && p.length === 2) return send(res, signalling.create(ip, (await json(req)).rid));
        if (req.method === 'GET' && p.length === 2) return send(res, signalling.list(ip, u.searchParams.get('rid')));
        if (p[3] === 'msgs' && req.method === 'POST') { const b = await json(req); return send(res, signalling.post(ip, p[2], b.from, b.body)); }
        if (p[3] === 'msgs' && req.method === 'GET') return send(res, await signalling.get(ip, p[2], u.searchParams.get('for'), Number(u.searchParams.get('after') ?? -1), Number(u.searchParams.get('wait') ?? 0) * 1000));
        if (req.method === 'DELETE') return send(res, signalling.close(p[2]));
      }
      if (p[1] === 'files') {
        if (req.method === 'POST' && p.length === 2) return send(res, await store.create(tok, await json(req)));
        if (p.length === 3 && req.method === 'GET') return send(res, store.meta(p[2]));
        if (p.length === 3 && req.method === 'DELETE') return send(res, await store.remove(p[2], tok));
        if (p[3] === 'parts' && req.method === 'PUT') return send(res, await store.putPart(tok, p[2], Number(p[4]), await readBody(req, limits.storage.maxPartBytes + 64), req.headers['x-part-sha256']));
        if (p[3] === 'parts' && req.method === 'GET') return send(res, await store.getPart(p[2], Number(p[4])));
        if (p[3] === 'complete' && req.method === 'POST') return send(res, await store.complete(tok, p[2]));
        if (p[3] === 'report' && req.method === 'POST') return send(res, await store.report(p[2]));
      }
      if (p[1] === 'usage' && req.method === 'GET') { const s = store.usage(tok); if (s.status !== 200) return send(res, s); const dev = store.deviceOf(tok); return send(res, { status: 200, body: { ...s.body, ...relay.usage(dev) } }); }
      if (p[1] === 'turn' && req.method === 'POST') { const dev = store.deviceOf(tok); if (!dev) return send(res, { status: 401, error: 'Missing device token.' }); return send(res, relay.credentials(dev)); }
      if (p[1] === 'relay-usage' && req.method === 'POST') { const dev = store.deviceOf(tok); if (!dev) return send(res, { status: 401, error: 'Missing device token.' }); return send(res, relay.report(dev, (await json(req)).bytes)); }
      send(res, { status: 404, error: 'Not found' });
    } catch (e) { send(res, { status: e.status ?? 500, error: e.status ? 'Request refused.' : 'Server error.' }); if (!e.status) log('ERROR ' + e.stack); }
  });
  const timer = setInterval(() => store.sweep().catch(() => {}), 10 * 60_000); timer.unref?.();
  server.on('close', () => clearInterval(timer));
  return { server, store, signalling, relay };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const here = path.dirname(fileURLToPath(import.meta.url));
  const limits = JSON.parse(readFileSync(path.join(here, '..', 'limits.json'), 'utf8'));
  const turn = { turnUrls: (process.env.TURN_URLS ?? '').split(',').filter(Boolean), secret: process.env.TURN_SECRET ?? '' };
  const { server } = buildServer({ limits, dataDir: process.env.DATA_DIR ?? path.join(here, '..', 'data'), turn });
  server.listen(Number(process.env.PORT ?? 8787), () => console.log('BigSend helper listening on', server.address().port));
}
