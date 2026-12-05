import { HELPER } from './config.js';
import { Helper, upload, download, newKey, safeName } from './bscore.js';
const $ = (id) => document.getElementById(id);
const token = localStorage.bsToken ?? (localStorage.bsToken = newKey());
const helper = new Helper(HELPER, token);
const say = (el, text, cls = '') => { el.textContent = text; el.className = 'msg ' + cls; };
const mb = (n) => (n / 1048576).toFixed(n > 1e9 ? 0 : 1) + ' MB';

for (const b of document.querySelectorAll('.tabs button')) b.onclick = () => show(b.dataset.t);
function show(t) { for (const b of document.querySelectorAll('.tabs button')) b.classList.toggle('on', b.dataset.t === t); for (const s of ['send', 'recv']) $(s).classList.toggle('hide', s !== t); }

// ---- send ----
function picked() { const f = $('file').files[0]; $('goSend').disabled = !f; $('share').classList.add('hide'); say($('upMsg'), ''); $('dropTitle').textContent = f ? f.name : 'Drop a file here or click to choose'; $('dropSub').textContent = f ? mb(f.size) : 'Up to 2 GB per file'; }
$('file').onchange = picked;
for (const ev of ['dragenter', 'dragover']) $('drop').addEventListener(ev, (e) => { e.preventDefault(); $('drop').classList.add('over'); });
for (const ev of ['dragleave', 'drop']) $('drop').addEventListener(ev, (e) => { e.preventDefault(); $('drop').classList.remove('over'); });
$('drop').addEventListener('drop', (e) => { if (e.dataTransfer.files[0]) { $('file').files = e.dataTransfer.files; picked(); } });
$('goSend').onclick = async () => {
  const f = $('file').files[0]; if (!f) return; $('goSend').disabled = true; $('upBar').classList.remove('hide'); $('share').classList.add('hide');
  const rk = 'bsUp:' + f.name + ':' + f.size + ':' + f.lastModified; let resume = null; try { resume = JSON.parse(localStorage[rk] ?? 'null'); } catch { /* ignore */ }
  try {
    say($('upMsg'), resume ? 'Continuing the earlier upload…' : 'Preparing…');
    const r = await upload(helper, f, { resume, onCreated: (h) => { localStorage[rk] = JSON.stringify(h); }, onProgress: (d, t) => { $('upBar').value = (d / t) * 100; say($('upMsg'), `Uploading ${mb(d)} of ${mb(t)}`); } });
    delete localStorage[rk];
    $('shareLink').value = `${location.origin}${location.pathname}#r=${r.id}.${r.key}`; $('share').classList.remove('hide'); say($('upMsg'), 'Done. Your file is stored encrypted for 48 hours.', 'ok');
  } catch (e) { say($('upMsg'), e.message, 'err'); } finally { $('goSend').disabled = false; }
};
$('copy').onclick = async () => { $('shareLink').select(); try { await navigator.clipboard.writeText($('shareLink').value); $('copy').textContent = 'Copied'; } catch { /* user can copy by hand */ } };

// ---- receive ----
function parseLink(s) { const m = /([0-9a-f]{32})[.:/ ]+([0-9a-f]{64})/i.exec(s.replace(/^.*#r=/, '')); return m ? { id: m[1].toLowerCase(), key: m[2].toLowerCase() } : null; }
async function receive() {
  const p = parseLink($('recvLink').value); if (!p) return say($('dnMsg'), "That doesn't look like a BigSend share link.", 'err');
  $('goRecv').disabled = true; $('dnBar').classList.remove('hide');
  try {
    say($('dnMsg'), 'Connecting…');
    const r = await download(helper, p.id, p.key, { onProgress: (d, t) => { $('dnBar').value = (d / t) * 100; say($('dnMsg'), `Downloading ${mb(d)} of ${mb(t)}`); } });
    const a = document.createElement('a'); a.href = URL.createObjectURL(r.blob); a.download = safeName(r.name); document.body.append(a); a.click(); a.remove();
    say($('dnMsg'), `Saved “${safeName(r.name)}”. Checked: every part and the whole file match.`, 'ok');
  } catch (e) { say($('dnMsg'), e.message, 'err'); } finally { $('goRecv').disabled = false; }
}
$('goRecv').onclick = receive;
if (location.hash.startsWith('#r=')) { $('recvLink').value = location.href; show('recv'); }

// ---- app + install ----
fetch('version.json', { cache: 'no-store' }).then((r) => r.json()).then((j) => { $('ver').textContent = `Version ${j.versionName}${j.notes ? ' – ' + j.notes : ''}`; $('apk').href = j.apkUrl; }).catch(() => {});
let deferred; addEventListener('beforeinstallprompt', (e) => { e.preventDefault(); deferred = e; $('install').classList.remove('hide'); });
$('install').onclick = async () => { if (deferred) { deferred.prompt(); deferred = null; $('install').classList.add('hide'); } };
if ('serviceWorker' in navigator) navigator.serviceWorker.register('sw.js').catch(() => {});

// Any "Send a file" button: go to the Send box and open the file picker.
for (const a of document.querySelectorAll('.sendnow')) a.addEventListener('click', (e) => { e.preventDefault(); show('send'); scrollTo({ top: 0, behavior: 'smooth' }); setTimeout(() => $('file').click(), 250); });
