// Сервер аккаунтов ARGEDA TV 2 на своём VPS: тот же server/google/Code.gs, запущенный в Node.
// Заглушки Apps Script: таблица Google → файл db.json, свойства скрипта → тот же файл. Один код сервера на Google и на VPS.
//   node server/node/server.mjs            — слушает PORT (8080) на 127.0.0.1, данные в DATA_DIR (/var/lib/argeda)
//   node server/node/server.mjs --check    — только проверить, что Code.gs загружается
// Сверх протокола Code.gs (только диспетчер): a=restore — заменить базу копией из a=backup;
// a=tg_setup — куда каждую ночь отправлять копию базы (бот Telegram). list отдаёт rev: Админ не качает базу, если она не менялась.
import { createServer } from 'node:http';
import { readFileSync, writeFileSync, renameSync, mkdirSync, existsSync, readdirSync, unlinkSync, openSync, fsyncSync, closeSync, statSync, createReadStream } from 'node:fs';
import { createHash, randomUUID, pbkdf2Sync } from 'node:crypto';
import { gzipSync } from 'node:zlib';
import vm from 'node:vm';
import path from 'node:path';

const root = path.resolve(path.dirname(new URL(import.meta.url).pathname), '../..');
const DATA = process.env.DATA_DIR || '/var/lib/argeda';
const PORT = +process.env.PORT || 8080;
const DB = path.join(DATA, 'db.json');

let st = { sheets: {}, props: {} };
let dirty = false, changed = false; // dirty — файл не записан; changed — данные поменялись с прошлого ответа

// ---- лист таблицы: строки [ключ, JSON] ----
function sheet(name) {
  const rows = st.sheets[name] || (st.sheets[name] = []);
  return {
    getLastRow: () => { let n = rows.length; while (n && rows[n - 1].every((v) => v === '')) n--; return n; },
    getRange: (r, c, n) => ({
      getValues: () => rows.slice(r - 1, r - 1 + n).map((x) => x.slice()),
      setValues: (v) => { v.forEach((x, i) => { rows[r - 1 + i] = x.map((y) => (y == null ? '' : y)); }); dirty = changed = true; },
      clearContent: () => { for (let i = r - 1; i < r - 1 + n && i < rows.length; i++) rows[i] = ['', '']; dirty = changed = true; },
    }),
    clearContents: () => { rows.length = 0; dirty = changed = true; },
  };
}
const ss = { getId: () => 'vps', getSheetByName: (n) => (st.sheets[n] ? sheet(n) : null), insertSheet: (n) => { st.sheets[n] = []; dirty = changed = true; return sheet(n); } };

const ctx = {
  console, JSON, Date, Math, Object, Array, String, Number, RegExp, Error, isNaN, parseInt, parseFloat,
  PropertiesService: { getScriptProperties: () => ({ getProperty: (k) => st.props[k] ?? null, setProperty: (k, v) => { st.props[k] = String(v); dirty = changed = true; } }) },
  SpreadsheetApp: { openById: () => ss, create: () => ss },
  LockService: { getScriptLock: () => ({ waitLock() {}, releaseLock() {} }) }, // Node отвечает на запросы по одному
  ContentService: { MimeType: { JSON: 'json' }, createTextOutput: (t) => ({ t, setMimeType() { return this; } }) },
  Utilities: {
    DigestAlgorithm: { SHA_256: 'sha256' }, Charset: { UTF_8: 'utf8' }, sleep() {}, getUuid: randomUUID,
    computeDigest: (_a, s) => Array.from(createHash('sha256').update(s, 'utf8').digest()).map((b) => (b > 127 ? b - 256 : b)),
    pbkdf2: (p, salt, n) => pbkdf2Sync(String(p), String(salt), n, 32, 'sha256').toString('hex'),
  },
};
vm.createContext(ctx);
vm.runInContext(readFileSync(path.join(root, 'server/google/Code.gs'), 'utf8'), ctx, { filename: 'Code.gs' });
if (process.argv.includes('--check')) { console.log('Code.gs OK'); process.exit(0); }

// ---- хранение: атомарная запись + копия за каждый день (30 дней) ----
mkdirSync(path.join(DATA, 'backups'), { recursive: true });
if (existsSync(DB)) st = JSON.parse(readFileSync(DB, 'utf8'));
st.sheets ||= {}; st.props ||= {};
// Запись базы не чаще раза в 2 секунды: при сотнях приставок файл иначе переписывался бы на каждый опрос.
let rev = Date.now(), saveTimer = null;
function save() {
  if (changed) { rev++; changed = false; }
  if (!dirty) return;
  if (!saveTimer) saveTimer = setTimeout(saveNow, 2000);
}
function saveNow() {
  saveTimer = null;
  if (!dirty) return;
  const tmp = DB + '.tmp', body = JSON.stringify(st);
  writeFileSync(tmp, body);
  const fd = openSync(tmp, 'r'); fsyncSync(fd); closeSync(fd);
  renameSync(tmp, DB);
  dirty = false;
  const day = path.join(DATA, 'backups', 'db-' + new Date().toISOString().slice(0, 10) + '.json');
  if (!existsSync(day)) {
    writeFileSync(day, body);
    const old = readdirSync(path.join(DATA, 'backups')).filter((f) => f.startsWith('db-')).sort().slice(0, -30);
    old.forEach((f) => unlinkSync(path.join(DATA, 'backups', f)));
  }
}

function restore(body) {
  if (String(body.token || '') !== ctx.adminToken()) return { error: 'login', status: 401 };
  const t = body.backup && body.backup.tables;
  if (!t || typeof t !== 'object' || !t.users) return { error: 'Нет таблиц в копии', status: 400 };
  for (const [name, rows] of Object.entries(t)) {
    if (!/^[a-z]+$/.test(name) || !rows || typeof rows !== 'object') continue;
    st.sheets[name] = Object.keys(rows).map((k) => [k, JSON.stringify(rows[k])]);
  }
  dirty = changed = true;
  const n = (x) => Object.keys(t[x] || {}).length;
  return { ok: true, users: n('users'), devices: n('devices'), payments: n('payments'), packs: n('packs') };
}

for (const sig of ['SIGTERM', 'SIGINT']) process.on(sig, () => { try { saveNow(); } finally { process.exit(0); } });

// ---- копия базы каждую ночь в Telegram (бот диспетчера) ----
const TG = 'https://api.telegram.org/bot';
const mskDay = () => new Date(Date.now() + 3 * 3600e3).toISOString().slice(0, 10);
async function tg(method, form) {
  const r = await fetch(TG + st.props.TG_TOKEN + '/' + method, { method: 'POST', body: form, signal: AbortSignal.timeout(60000) });
  const j = await r.json().catch(() => ({}));
  if (!j.ok) throw new Error(j.description || 'Telegram ответил ' + r.status);
  return j.result;
}
async function sendBackup(why) {
  const b = JSON.parse(ctx.doPost({ parameter: { a: 'backup' }, postData: { contents: JSON.stringify({ token: ctx.adminToken() }) } }).t);
  if (!b.tables) throw new Error('копия не собралась');
  const n = (x) => Object.keys(b.tables[x] || {}).length;
  const f = new FormData();
  f.append('chat_id', st.props.TG_CHAT);
  f.append('caption', `ARGEDA: копия базы ${mskDay()}${why ? ' (' + why + ')' : ''}. Клиентов ${n('users')}, приставок ${n('devices')}, оплат ${n('payments')}. Восстановить: Админ → Настройки → «Восстановить из копии».`);
  f.append('document', new Blob([gzipSync(JSON.stringify(b))]), 'argeda-baza-' + mskDay() + '.json.gz');
  await tg('sendDocument', f);
  st.props.TG_LAST = mskDay(); st.props.TG_ERR = ''; dirty = true; save();
}
async function tgSetup(body) {
  if (String(body.token || '') !== ctx.adminToken()) return { error: 'login', status: 401 };
  const t = String(body.tg || '').trim();
  if (!t) { delete st.props.TG_TOKEN; delete st.props.TG_CHAT; dirty = true; save(); return { ok: true, tg: '' }; }
  if (!/^\d+:[A-Za-z0-9_-]{30,}$/.test(t)) return { error: 'Это не похоже на ключ бота: он выглядит как 123456:ABC…', status: 400 };
  const old = st.props.TG_TOKEN;
  st.props.TG_TOKEN = t;
  try {
    const up = await tg('getUpdates', new URLSearchParams({ limit: '50' }));
    const m = up.map((u) => u.message || u.my_chat_member || u.channel_post).filter((x) => x && x.chat).pop();
    if (!m) throw new Error('Бот пока никто не писал. Откройте бота в Telegram, нажмите «Старт» и повторите');
    st.props.TG_CHAT = String(m.chat.id); dirty = true;
    await sendBackup('проверка');
    return { ok: true, tg: m.chat.title || m.chat.first_name || m.chat.username || 'чат' };
  } catch (e) {
    if (old) st.props.TG_TOKEN = old; else delete st.props.TG_TOKEN;
    return { error: 'Telegram: ' + e.message, status: 400 };
  }
}
setInterval(() => {
  const hour = new Date(Date.now() + 3 * 3600e3).getUTCHours();
  if (!st.props.TG_TOKEN || !st.props.TG_CHAT || hour !== 3 || st.props.TG_LAST === mskDay()) return;
  sendBackup('').catch((e) => { console.error('копия в Telegram:', e.message); st.props.TG_ERR = mskDay() + ': ' + e.message; dirty = true; save(); });
}, 10 * 60000);

const PANEL = path.join(root, 'server/www/panel');
// Обновления приложений: копия ветки update2 (её кладёт sync-update.sh), чтобы приставкам не нужен был GitHub.
const UPDATE = process.env.UPDATE_DIR || path.join(DATA, 'update');
createServer((req, res) => {
  const u = new URL(req.url, 'http://x');
  const send = (code, type, body) => { res.writeHead(code, { 'Content-Type': type, 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': 'Content-Type', 'Cache-Control': 'no-store' }); res.end(body); };
  if (req.method === 'OPTIONS') return send(204, 'text/plain', '');
  if (u.pathname.startsWith('/panel/')) {
    const f = path.join(PANEL, path.normalize(u.pathname.slice(7)) || 'index.html');
    if (!f.startsWith(PANEL) || !existsSync(f)) return send(404, 'text/plain', 'not found');
    return send(200, f.endsWith('.html') ? 'text/html; charset=utf-8' : 'application/octet-stream', readFileSync(f));
  }
  if (u.pathname.startsWith('/update/') && (req.method === 'GET' || req.method === 'HEAD')) {
    const name = u.pathname.slice(8);
    const f = path.join(UPDATE, name);
    if (!/^[A-Za-z0-9._-]+\.(apk|json)$/.test(name) || !existsSync(f)) return send(404, 'text/plain', 'not found');
    const size = statSync(f).size;
    res.writeHead(200, { 'Content-Type': name.endsWith('.apk') ? 'application/vnd.android.package-archive' : 'application/json; charset=utf-8', 'Content-Length': size, 'Access-Control-Allow-Origin': '*', 'Cache-Control': name.endsWith('.json') ? 'no-store' : 'public, max-age=86400' });
    if (req.method === 'HEAD') return res.end();
    return createReadStream(f).pipe(res);
  }
  if (req.method !== 'POST') return send(200, 'application/json; charset=utf-8', ctx.doGet().t);
  let body = '', size = 0;
  req.on('data', (c) => { size += c.length; if (size > 8e6) req.destroy(); else body += c; });
  // Адрес клиента: Caddy кладёт его последним в X-Forwarded-For (по нему лимит ошибок входа).
  const ip = String(req.headers['x-forwarded-for'] || req.socket.remoteAddress || '').split(',').pop().trim();
  req.on('end', async () => {
    let out;
    try {
      const a = u.searchParams.get('a');
      let b = {};
      if (a === 'restore' || a === 'tg_setup' || a === 'list') { try { b = JSON.parse(body) || {}; } catch { /* пусто */ } }
      if (a === 'restore') out = JSON.stringify(restore(b));
      else if (a === 'tg_setup') out = JSON.stringify(await tgSetup(b));
      else if (a === 'list' && b.rev && String(b.rev) === String(rev) && String(b.token || '') === ctx.adminToken()) out = JSON.stringify({ same: true, rev, now: Date.now() });
      else {
        out = ctx.doPost({ parameter: Object.fromEntries(u.searchParams), postData: { contents: body }, ip }).t;
        if (a === 'list' && out.startsWith('{"users"')) {
          const tgInfo = { on: !!(st.props.TG_TOKEN && st.props.TG_CHAT), last: st.props.TG_LAST || '', err: st.props.TG_ERR || '' };
          out = '{"rev":' + JSON.stringify(changed ? rev + 1 : rev) + ',"tg":' + JSON.stringify(tgInfo) + ',' + out.slice(1);
        }
      }
      save();
    } catch (e) {
      console.error(e);
      out = JSON.stringify({ error: 'Ошибка сервера', status: 500 });
    }
    send(200, 'application/json; charset=utf-8', out);
  });
}).listen(PORT, '127.0.0.1', () => console.log('ARGEDA сервер: 127.0.0.1:' + PORT + ', данные ' + DATA));
