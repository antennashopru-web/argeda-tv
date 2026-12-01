// Локальный запуск server/google/Code.gs в Node (заглушки Apps Script) + раздача панели: для проверки и скриншотов.
// node server/test/gas-local.mjs [порт]  → http://localhost:порт/panel/index.html?api=/exec
import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { createHash, randomUUID } from 'node:crypto';
import vm from 'node:vm';
import path from 'node:path';

const root = path.resolve(path.dirname(new URL(import.meta.url).pathname), '../..');
const props = {}, sheets = {};
const sheet = (name) => {
  const rows = [];
  return {
    getLastRow: () => { let n = rows.length; while (n && rows[n - 1].every((v) => v === '')) n--; return n; },
    getRange: (r, c, n) => ({
      getValues: () => rows.slice(r - 1, r - 1 + n).map((x) => x.slice()),
      setValues: (v) => { v.forEach((x, i) => { rows[r - 1 + i] = x.slice(); }); },
      clearContent: () => { for (let i = r - 1; i < r - 1 + n && i < rows.length; i++) rows[i] = ['', '']; },
    }),
    clearContents: () => { rows.length = 0; },
  };
};
const ss = { getId: () => 'local', getSheetByName: (n) => sheets[n] || null, insertSheet: (n) => (sheets[n] = sheet(n)) };
const ctx = {
  console, JSON, Date, Math, Object, Array, String, Number,
  PropertiesService: { getScriptProperties: () => ({ getProperty: (k) => props[k] ?? null, setProperty: (k, v) => { props[k] = v; } }) },
  SpreadsheetApp: { openById: () => ss, create: () => ss },
  LockService: { getScriptLock: () => ({ waitLock() {}, releaseLock() {} }) },
  ContentService: { MimeType: { JSON: 'json' }, createTextOutput: (t) => ({ t, setMimeType() { return this; } }) },
  Utilities: {
    DigestAlgorithm: { SHA_256: 'sha256' }, Charset: { UTF_8: 'utf8' }, sleep() {}, getUuid: randomUUID,
    computeDigest: (_a, s) => Array.from(createHash('sha256').update(s, 'utf8').digest()).map((b) => (b > 127 ? b - 256 : b)),
  },
};
vm.createContext(ctx);
let code = readFileSync(path.join(root, 'server/google/Code.gs'), 'utf8');
if (process.env.ADMIN_PASS) { // локальный пароль для проверки
  const salt = 'localsalt';
  code = code.replace(/var ADMIN_SALT = '[^']*'/, `var ADMIN_SALT = '${salt}'`).replace(/var ADMIN_HASH = '[^']*'/, `var ADMIN_HASH = '${createHash('sha256').update(salt + process.env.ADMIN_PASS).digest('hex')}'`);
}
vm.runInContext(code, ctx);

const port = +process.argv[2] || 8787;
createServer((req, res) => {
  const u = new URL(req.url, 'http://x');
  if (u.pathname === '/exec') {
    let body = '';
    req.on('data', (c) => (body += c));
    req.on('end', () => {
      const out = req.method === 'POST' ? ctx.doPost({ parameter: Object.fromEntries(u.searchParams), postData: { contents: body } }) : ctx.doGet();
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', 'Access-Control-Allow-Origin': '*' });
      res.end(out.t);
    });
    return;
  }
  try {
    const f = readFileSync(path.join(root, 'server/www', path.normalize(u.pathname)));
    res.writeHead(200, { 'Content-Type': u.pathname.endsWith('.html') ? 'text/html; charset=utf-8' : 'application/octet-stream' });
    res.end(f);
  } catch { res.writeHead(404); res.end(); }
}).listen(port, () => console.log('http://localhost:' + port + '/panel/index.html?api=/exec'));
