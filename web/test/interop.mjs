// CLI used by the Kotlin interop test: node interop.mjs up <base> <file> | down <base> <id> <key> <out>
import { readFileSync, writeFileSync } from 'node:fs'; import { Helper, upload, download, newKey } from '../bscore.js';
const [mode, base, a, b, c] = process.argv.slice(2); const h = new Helper(base, newKey());
if (mode === 'up') { const buf = readFileSync(a); const r = await upload(h, new File([buf], 'web-made.bin'), { partSize: 1024 * 1024 }); console.log(JSON.stringify(r)); }
else { const r = await download(h, a, b); writeFileSync(c, new Uint8Array(await r.blob.arrayBuffer())); console.log(JSON.stringify({ name: r.name })); }
