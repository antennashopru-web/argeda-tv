/*
 * ARGEDA TV 2 — сервер аккаунтов на Google Apps Script (бесплатно, под Gmail диспетчера).
 * Тот же протокол, что у server/www/api.php (Beget): приложения не нужно менять при переезде,
 * меняется только адрес сервера. Данные лежат в таблице Google «ARGEDA TV — база» (создаётся сама).
 *
 * Обычно этот файл НЕ вставляют руками: в Google стоит Loader.gs, он сам скачивает этот код из main.
 * Вручную (запасной путь): script.google.com → проект → вставить этот файл → Развернуть → Новое развёртывание →
 * Веб-приложение, «Запуск от имени: я», «У кого есть доступ: все» → скопировать адрес веб-приложения.
 */

// Пароль диспетчера: SHA-256(соль + пароль). Пароль хранится в файлах проекта, не здесь.
var ADMIN_SALT = '5d8fbcbcc46ed178';
var ADMIN_HASH = 'd4c092cebf234d77a6280c1dc001441082004447787517159f125188de9e0957';

var SETTING_KEYS = ['phone', 'qr', 'payText', 'suspendText', 'waitText', 'p1', 'p2', 'p3', 'p12', 'remindDays', 'graceDays', 'noSignup', 'promo', 'ad'];
var NUM_SETTINGS = ['p1', 'p2', 'p3', 'p12', 'graceDays'];
var PLANS = { 1: '1 месяц', 2: '2 месяца', 3: '3 месяца', 12: '1 год' };

function ApiError(msg, code) { this.msg = msg; this.code = code || 400; }
function fail(msg, code) { throw new ApiError(msg, code); }

function json(o) { return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON); }

function doGet() { return json({ ok: true, service: 'argeda-tv' }); }

function doPost(e) {
  var lock = LockService.getScriptLock();
  try {
    lock.waitLock(20000);
    var body = {};
    try { body = JSON.parse((e.postData && e.postData.contents) || '{}') || {}; } catch (x) { body = {}; }
    var a = (e.parameter && e.parameter.a) || '';
    var db = new Db();
    var r = route(a, body, db);
    db.flush();
    return json(r);
  } catch (err) {
    if (err instanceof ApiError) return json({ error: err.msg, status: err.code });
    console.error(err && err.stack || err);
    return json({ error: 'Ошибка сервера', status: 500 });
  } finally {
    try { lock.releaseLock(); } catch (x) {}
  }
}

// ---------- Хранилище: таблица Google, по листу на сущность (ключ | JSON) ----------

function Db() {
  var props = PropertiesService.getScriptProperties();
  var id = props.getProperty('SHEET_ID');
  var ss = null;
  if (id) { try { ss = SpreadsheetApp.openById(id); } catch (x) { ss = null; } }
  if (!ss) {
    ss = SpreadsheetApp.create('ARGEDA TV — база');
    props.setProperty('SHEET_ID', ss.getId());
  }
  this.ss = ss;
  this.cache = {};
  this.dirty = {};
}
Db.prototype.table = function (name) {
  if (this.cache[name]) return this.cache[name];
  var sh = this.ss.getSheetByName(name) || this.ss.insertSheet(name);
  var n = sh.getLastRow();
  var rows = n ? sh.getRange(1, 1, n, 2).getValues() : [];
  var t = {};
  rows.forEach(function (r) { if (r[0] !== '') { try { t[String(r[0])] = JSON.parse(r[1]); } catch (x) {} } });
  this.cache[name] = t;
  return t;
};
Db.prototype.put = function (name, key, obj) { this.table(name)[String(key)] = obj; this.dirty[name] = true; };
Db.prototype.del = function (name, key) { delete this.table(name)[String(key)]; this.dirty[name] = true; };
Db.prototype.flush = function () {
  for (var name in this.dirty) {
    var sh = this.ss.getSheetByName(name);
    var t = this.cache[name];
    var rows = Object.keys(t).map(function (k) { return [k, JSON.stringify(t[k])]; });
    sh.clearContents();
    if (rows.length) sh.getRange(1, 1, rows.length, 2).setValues(rows);
  }
  this.dirty = {};
};
Db.prototype.nextId = function (name) {
  var ids = Object.keys(this.table(name)).map(Number).filter(function (x) { return x > 0; });
  return ids.length ? Math.max.apply(null, ids) + 1 : 1;
};

// ---------- Общее ----------

function sha256(s) {
  return Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, s, Utilities.Charset.UTF_8)
    .map(function (b) { return ((b + 256) % 256).toString(16).padStart(2, '0'); }).join('');
}
function hashPass(salt, p) { var h = salt + p; for (var i = 0; i < 50; i++) h = sha256(salt + h); return h; }
function newSalt() { return Utilities.getUuid().replace(/-/g, '').slice(0, 16); }
function str(v, max) { return String(v == null ? '' : v).trim().slice(0, max); }
function now() { return Date.now(); }

function settings(db) {
  var t = db.table('settings'), r = {};
  SETTING_KEYS.forEach(function (k) {
    if (!(k in t)) return;
    var v = t[k];
    if (NUM_SETTINGS.indexOf(k) >= 0) v = Number(v) || 0;
    if (k === 'noSignup') v = !!v;
    r[k] = v;
  });
  return r;
}

function ctl(u, db) {
  var c = {};
  ['name', 'status', 'plan', 'msg'].forEach(function (k) { if (u[k]) c[k] = u[k]; });
  c.bill = u.bill !== false;
  if (u.ads) c.ads = true;
  if (u.paidUntil > 0) c.paidUntil = u.paidUntil;
  if (u.price != null) c.price = u.price;
  if (u.playlist) {
    var pl = JSON.parse(JSON.stringify(u.playlist));
    // Пакет каналов: приставке нужна только версия, сами каналы она скачивает отдельно (a=pack), когда версия меняется.
    if (pl.pkg) { var m = db && db.table('packv')[String(pl.pkg)]; if (m) pl.pkgV = m.updated; else delete pl.pkg; }
    c.playlist = pl;
  }
  return c;
}

function cleanLogin(v) {
  var l = String(v == null ? '' : v).trim().toLowerCase();
  if (!/^[a-z0-9._-]{3,40}$/.test(l) && !/^\+?\d{6,15}$/.test(l)) fail('Логин: от 3 символов, латинские буквы, цифры, точка, дефис (или номер телефона)');
  return l;
}
function checkPassword(v) {
  var p = String(v == null ? '' : v);
  if (p.length < 4) fail('Пароль — не меньше 4 символов');
  if (p.length > 100) fail('Слишком длинный пароль');
  return p;
}
function findLogin(db, login) {
  var t = db.table('users');
  for (var id in t) if (t[id].login === login) return t[id];
  return null;
}

// ---------- Приложение клиента ----------

function keyHash(b) {
  var k = String(b.key || '');
  if (!/^[0-9a-f]{32,128}$/.test(k)) fail('bad key');
  return sha256(k);
}

function touchDevice(db, b) {
  var h = keyHash(b), t = db.table('devices'), d = t[h], ts = now();
  if (!d) d = { id: db.nextId('devmap'), created: ts, user_id: null };
  d.model = str(b.model, 100); d.ver = str(b.ver, 40); d.android = str(b.android, 20); d.seen = ts;
  if (!t[h]) db.put('devmap', d.id, h);
  db.put('devices', h, d);
  return { hash: h, d: d };
}

function state(db, u) {
  var s = settings(db);
  if (!u) return { auth: false, settings: s, now: now() };
  u.seen = now();
  db.put('users', u.id, u);
  return { auth: true, login: u.login, ctl: ctl(u, db), settings: s, now: now() };
}

function hello(db, b) {
  var x = touchDevice(db, b);
  return state(db, x.d.user_id ? db.table('users')[x.d.user_id] : null);
}

function clientLogin(db, b) {
  var x = touchDevice(db, b);
  Utilities.sleep(300);
  var u = findLogin(db, String(b.login || '').trim().toLowerCase());
  if (!u || hashPass(u.salt, String(b.password || '')) !== u.pass) fail('Неверный логин или пароль', 403);
  x.d.user_id = u.id; db.put('devices', x.hash, x.d);
  return state(db, u);
}

function register(db, b) {
  if (settings(db).noSignup) fail('Регистрация закрыта. Получите логин и пароль у оператора', 403);
  var x = touchDevice(db, b);
  var login = cleanLogin(b.login), pass = checkPassword(b.password);
  if (findLogin(db, login)) fail('Такой логин уже занят, придумайте другой', 409);
  var salt = newSalt();
  var u = { id: db.nextId('users'), login: login, salt: salt, pass: hashPass(salt, pass), name: str(b.name, 120), phone: str(b.phone, 40),
    note: '', selfReg: true, created: now(), seen: now(), status: '', bill: true, paidUntil: 0, plan: '', price: null, msg: '', playlist: null };
  db.put('users', u.id, u);
  x.d.user_id = u.id; db.put('devices', x.hash, x.d);
  return state(db, u);
}

function clientLogout(db, b) {
  var h = keyHash(b), d = db.table('devices')[h];
  if (d) { d.user_id = null; db.put('devices', h, d); }
  return { ok: true };
}

// ---------- Диспетчер ----------

// Токен входа диспетчера: из пароля и случайного секрета, который хранится только в свойствах скрипта
// (создаётся сам при первом входе). Код открыт на GitHub, поэтому по одному коду токен посчитать нельзя.
function adminToken() {
  var props = PropertiesService.getScriptProperties(), sec = props.getProperty('ADMIN_SECRET');
  if (!sec) { sec = Utilities.getUuid() + Utilities.getUuid(); props.setProperty('ADMIN_SECRET', sec); }
  return sha256(ADMIN_HASH + ':' + sec);
}
function requireAdmin(b) { if (String(b.token || '') !== adminToken()) fail('login', 401); }

function adminLogin(b) {
  Utilities.sleep(400);
  if (!b.password || sha256(ADMIN_SALT + String(b.password)) !== ADMIN_HASH) fail('Неверный пароль', 403);
  return { ok: true, token: adminToken() };
}

function userRow(u, db) {
  return { id: u.id, login: u.login, phone: u.phone || '', note: u.note || '', selfReg: !!u.selfReg, created: u.created || 0, seen: u.seen || 0, ctl: ctl(u, db) };
}

function listAll(db) {
  var users = Object.keys(db.table('users')).map(function (k) { return userRow(db.table('users')[k], db); })
    .sort(function (a, b) { return b.created - a.created; });
  var devs = [], dt = db.table('devices');
  for (var h in dt) {
    var d = dt[h];
    if (d.user_id) devs.push({ id: d.id, user_id: d.user_id, model: d.model || '', ver: d.ver || '', android: d.android || '', ip: '', created: d.created || 0, seen: d.seen || 0 });
  }
  devs.sort(function (a, b) { return b.seen - a.seen; });
  var pt = db.table('payments');
  var pays = Object.keys(pt).map(function (k) { return pt[k]; }).sort(function (a, b) { return b.at - a.at; }).slice(0, 3000);
  return { users: users, devices: devs, payments: pays, settings: settings(db), packs: packList(db), now: now() };
}

function mustUser(db, id) { var u = db.table('users')[String(Number(id) || 0)]; if (!u) fail('Клиент не найден', 404); return u; }

function create(db, b) {
  var login = cleanLogin(b.login), pass = checkPassword(b.password);
  if (findLogin(db, login)) fail('Такой логин уже занят', 409);
  var salt = newSalt();
  var u = { id: db.nextId('users'), login: login, salt: salt, pass: hashPass(salt, pass), name: str(b.name, 120), phone: str(b.phone, 40),
    note: str(b.note, 255), selfReg: false, created: now(), seen: 0, status: '', bill: true, paidUntil: 0, plan: '', price: null, msg: '', playlist: null };
  db.put('users', u.id, u);
  return { ok: true, user: userRow(u, db) };
}

function save(db, b) {
  var u = mustUser(db, b.id), f = b.set || {};
  var lim = { name: 120, phone: 40, note: 255, msg: 255, plan: 40 };
  for (var k in lim) if (k in f) u[k] = str(f[k], lim[k]);
  if ('password' in f) { u.salt = newSalt(); u.pass = hashPass(u.salt, checkPassword(f.password)); }
  if ('status' in f) {
    if (['', 'active', 'suspended', 'pay'].indexOf(String(f.status)) < 0) fail('bad status');
    u.status = String(f.status);
  }
  if ('bill' in f) u.bill = !!f.bill;
  if ('ads' in f) u.ads = !!f.ads;
  if ('price' in f) u.price = f.price === null || f.price === '' ? null : Math.max(0, Math.round(Number(f.price) || 0));
  if ('paidUntil' in f) u.paidUntil = Math.max(0, Math.round(Number(f.paidUntil) || 0));
  if ('playlist' in f) {
    var pl = f.playlist;
    if (pl === null) u.playlist = null;
    else {
      var c = { type: pl.type === 'xtream' ? 'xtream' : 'm3u' };
      var pk = { name: 80, url: 2000, server: 300, user: 120, pass: 120, epg: 2000 };
      for (var x in pk) { var v = str(pl[x], pk[x]); if (v) c[x] = v; }
      var pid = Number(pl.pkg) || 0;
      if (pid) { if (!db.table('packv')[String(pid)]) fail('Пакет каналов не найден', 404); c.pkg = pid; }
      u.playlist = c;
    }
  }
  db.put('users', u.id, u);
  return { ok: true, user: userRow(u, db) };
}

/** +N месяцев по московскому времени (UTC+3, без перехода на летнее время). */
function addMonths(ms, n) {
  var off = 3 * 3600000, d = new Date(ms + off), day = d.getUTCDate();
  var t = new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth() + n, 1, d.getUTCHours(), d.getUTCMinutes(), d.getUTCSeconds(), d.getUTCMilliseconds()));
  var last = new Date(Date.UTC(t.getUTCFullYear(), t.getUTCMonth() + 1, 0)).getUTCDate();
  t.setUTCDate(Math.min(day, last));
  return t.getTime() - off;
}

function extend(db, b) {
  var u = mustUser(db, b.id), months = Number(b.months) || 0;
  if (!PLANS[months]) fail('bad months');
  var s = settings(db);
  var amount = b.amount != null && b.amount !== '' ? Math.max(0, Math.round(Number(b.amount) || 0)) : (Number(s['p' + months]) || 0);
  var ts = now(), until = addMonths(Math.max(ts, u.paidUntil || 0), months);
  u.paidUntil = until; u.plan = PLANS[months]; u.status = 'active'; u.msg = ''; u.bill = true;
  db.put('users', u.id, u);
  var pid = db.nextId('payments');
  db.put('payments', pid, { id: pid, user_id: u.id, login: u.login, name: u.name || '', at: ts, months: months, plan: PLANS[months], amount: amount, until: until });
  return { ok: true, until: until };
}

function deleteUser(db, b) {
  var u = mustUser(db, b.id), dt = db.table('devices');
  for (var h in dt) if (dt[h].user_id === u.id) { dt[h].user_id = null; db.put('devices', h, dt[h]); }
  db.del('users', u.id);
  return { ok: true };
}

function unbind(db, b) {
  var h = db.table('devmap')[String(Number(b.device) || 0)], d = h && db.table('devices')[h];
  if (d) { d.user_id = null; db.put('devices', h, d); }
  return { ok: true };
}

function saveSettings(db, b) {
  var s = b.settings || {};
  SETTING_KEYS.forEach(function (k) {
    if (!(k in s)) return;
    var v = s[k];
    if (v === null || v === '') { db.del('settings', k); return; }
    if (k === 'noSignup') v = !!v;
    else if (NUM_SETTINGS.indexOf(k) >= 0) v = Math.max(0, Math.round(Number(v) || 0));
    else v = str(v, 1000);
    db.put('settings', k, v);
  });
  return { ok: true, settings: settings(db) };
}

// ---------- Пакеты каналов ----------
// Диспетчер в Админе отбирает каналы из большого плейлиста провайдера и раскладывает их по своим категориям.
// packs: id → { id, name, src, updated, cats: [{ n: 'Категория', ch: ['Название канала', …] }] }
// packv: id → { id, name, updated, count, cats } — короткая запись, её читает каждый hello.

var PACK_MAX = 48000; // ячейка таблицы Google вмещает 50 000 символов

function packList(db) {
  var t = db.table('packv'), used = {}, ut = db.table('users');
  for (var k in ut) { var p = ut[k].playlist; if (p && p.pkg) used[p.pkg] = (used[p.pkg] || 0) + 1; }
  return Object.keys(t).map(function (k) { var m = t[k]; return { id: m.id, name: m.name, updated: m.updated, count: m.count, cats: m.cats, users: used[m.id] || 0 }; })
    .sort(function (a, b) { return a.name < b.name ? -1 : a.name > b.name ? 1 : 0; });
}

function packGet(db, b) {
  var p = db.table('packs')[String(Number(b.id) || 0)];
  if (!p) fail('Пакет не найден', 404);
  return { ok: true, pack: p };
}

function packSave(db, b) {
  var name = str(b.name, 60);
  if (!name) fail('Введите название пакета');
  var cats = [], count = 0, seen = {};
  (Array.isArray(b.cats) ? b.cats : []).forEach(function (c) {
    var n = str(c && c.n, 60), ch = [];
    if (!n) return;
    (Array.isArray(c.ch) ? c.ch : []).forEach(function (x) {
      var v = str(x, 120), k = v.toLowerCase();
      if (v && !seen[k]) { seen[k] = 1; ch.push(v); }
    });
    if (ch.length) { cats.push({ n: n, ch: ch }); count += ch.length; }
  });
  if (!count) fail('В пакете нет каналов');
  var id = Number(b.id) || 0, t = db.table('packs');
  if (id && !t[String(id)]) fail('Пакет не найден', 404);
  if (!id) id = db.nextId('packs');
  var p = { id: id, name: name, src: str(b.src, 2000), updated: now(), cats: cats };
  if (JSON.stringify(p).length > PACK_MAX) fail('Слишком много каналов в одном пакете (' + count + '). Уберите часть или разделите на два пакета');
  db.put('packs', id, p);
  db.put('packv', id, { id: id, name: name, updated: p.updated, count: count, cats: cats.length });
  return { ok: true, pack: p, packs: packList(db) };
}

function packDelete(db, b) {
  var id = Number(b.id) || 0, ut = db.table('users'), n = 0;
  for (var k in ut) { var p = ut[k].playlist; if (p && p.pkg === id) n++; }
  if (n) fail('Пакет подключён у клиентов: ' + n + '. Сначала выберите им другой пакет');
  db.del('packs', id); db.del('packv', id);
  return { ok: true, packs: packList(db) };
}

/** Приставка скачивает свой пакет каналов, когда в hello поменялась его версия (pkgV). */
function clientPack(db, b) {
  var x = touchDevice(db, b), u = x.d.user_id ? db.table('users')[x.d.user_id] : null;
  if (!u) fail('login', 401);
  var pid = u.playlist && u.playlist.pkg, p = pid && db.table('packs')[String(pid)];
  if (!p) return { ok: true, pack: null };
  return { ok: true, pack: { id: p.id, name: p.name, updated: p.updated, cats: p.cats } };
}

function route(a, b, db) {
  switch (a) {
    case 'hello': return hello(db, b);
    case 'login': return clientLogin(db, b);
    case 'register': return register(db, b);
    case 'logout': return clientLogout(db, b);
    case 'pack': return clientPack(db, b);
    case 'admin_login': return adminLogin(b);
    case 'admin_logout': return { ok: true };
  }
  requireAdmin(b);
  switch (a) {
    case 'list': return listAll(db);
    case 'create': return create(db, b);
    case 'save': return save(db, b);
    case 'extend': return extend(db, b);
    case 'delete': return deleteUser(db, b);
    case 'unbind': return unbind(db, b);
    case 'settings': return saveSettings(db, b);
    case 'pack_get': return packGet(db, b);
    case 'pack_save': return packSave(db, b);
    case 'pack_delete': return packDelete(db, b);
  }
  fail('unknown', 404);
}
