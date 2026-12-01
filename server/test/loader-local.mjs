// Проверка загрузчика Loader.gs в Node: «скачивает» Code.gs (локальный файл), собирает сервер и отвечает на запросы;
// при недоступном GitHub работает на сохранённом коде.
import { readFileSync } from 'node:fs';
import { createHash, randomUUID } from 'node:crypto';
import vm from 'node:vm';
const props = {}, cache = {}, sheets = {};
let online = true;
const sheet = () => { const rows = []; return { getLastRow: () => rows.length, getRange: (r, c, n) => ({ getValues: () => rows.slice(0, n), setValues: (v) => { rows.length = 0; v.forEach((x) => rows.push(x)); } }), clearContents: () => { rows.length = 0; } }; };
const ss = { getId: () => 'x', getSheetByName: (n) => sheets[n] || null, insertSheet: (n) => (sheets[n] = sheet()) };
const code = readFileSync('server/google/Code.gs', 'utf8');
const ctx = vm.createContext({
  console, JSON, Date, Math, Object, Array, String, Number, Error,
  PropertiesService: { getScriptProperties: () => ({ getProperty: (k) => props[k] ?? null, setProperty: (k, v) => { props[k] = v; }, setProperties: (o) => Object.assign(props, o) }) },
  CacheService: { getScriptCache: () => ({ get: (k) => cache[k] ?? null, put: (k, v) => { cache[k] = v; } }) },
  UrlFetchApp: { fetch: () => { if (!online) throw new Error('offline'); return { getResponseCode: () => 200, getContentText: () => code }; } },
  SpreadsheetApp: { openById: () => ss, create: () => ss },
  LockService: { getScriptLock: () => ({ waitLock() {}, releaseLock() {} }) },
  ContentService: { MimeType: { JSON: 'json' }, createTextOutput: (t) => ({ t, setMimeType() { return this; } }) },
  Utilities: { DigestAlgorithm: {}, Charset: {}, sleep() {}, getUuid: randomUUID, computeDigest: (_a, s) => Array.from(createHash('sha256').update(s, 'utf8').digest()).map((b) => (b > 127 ? b - 256 : b)) },
});
vm.runInContext(readFileSync('server/google/Loader.gs', 'utf8'), ctx);
const call = (a, b) => JSON.parse(ctx.doPost({ parameter: { a }, postData: { contents: JSON.stringify(b) } }).t);
const fail = (m) => { console.error('ОШИБКА: ' + m); process.exit(1); };
if (!JSON.parse(ctx.doGet().t).ok) fail('doGet');
const key = 'ab'.repeat(16);
if (call('register', { key, login: 'test', password: '1234' }).auth !== true) fail('register');
if (call('admin_login', { password: 'x' }).status !== 403) fail('admin_login');
if (call('list', { token: 'x' }).status !== 401) fail('list без токена');
if (!(Number(props.argeda_code_n) > 1)) fail('код не сохранён');
for (const k in cache) delete cache[k];
online = false;
if (call('hello', { key }).login !== 'test') fail('работа без GitHub');
console.log('Загрузчик и Code.gs: OK');
