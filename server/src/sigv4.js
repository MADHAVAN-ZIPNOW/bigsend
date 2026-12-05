// AWS Signature V4 presigned URLs (S3-compatible: Cloudflare R2, Backblaze B2, MinIO). Standard HMAC-SHA256 from node:crypto; no custom crypto.
import { createHmac, createHash } from 'node:crypto';
const hmac = (k, d) => createHmac('sha256', k).update(d).digest();
const hex = (b) => b.toString('hex');
const enc = (s) => encodeURIComponent(s).replace(/[!'()*]/g, (c) => '%' + c.charCodeAt(0).toString(16).toUpperCase());
export function presign({ method, host, path, accessKey, secretKey, region = 'auto', service = 's3', expires = 3600, now = new Date(), extraQuery = {} }) {
  const amz = now.toISOString().replace(/[:-]|\.\d{3}/g, ''); const date = amz.slice(0, 8);
  const scope = `${date}/${region}/${service}/aws4_request`;
  const q = { 'X-Amz-Algorithm': 'AWS4-HMAC-SHA256', 'X-Amz-Credential': `${accessKey}/${scope}`, 'X-Amz-Date': amz, 'X-Amz-Expires': String(expires), 'X-Amz-SignedHeaders': 'host', ...extraQuery };
  const canonQ = Object.keys(q).sort().map((k) => `${enc(k)}=${enc(q[k])}`).join('&');
  const canonPath = path.split('/').map(enc).join('/');
  const canon = [method, canonPath, canonQ, `host:${host}\n`, 'host', 'UNSIGNED-PAYLOAD'].join('\n');
  const sts = ['AWS4-HMAC-SHA256', amz, scope, hex(createHash('sha256').update(canon).digest())].join('\n');
  const key = hmac(hmac(hmac(hmac('AWS4' + secretKey, date), region), service), 'aws4_request');
  return `https://${host}${canonPath}?${canonQ}&X-Amz-Signature=${hex(hmac(key, sts))}`;
}
