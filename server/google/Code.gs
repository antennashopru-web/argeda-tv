/*
 * ARGEDA TV 2 — сервер аккаунтов на Google Apps Script (бесплатно, под Gmail диспетчера).
 * Тот же протокол, что у server/www/api.php (Beget): приложения не нужно менять при переезде,
 * меняется только адрес сервера. Данные лежат в таблице Google «ARGEDA TV — база» (создаётся сама).
 *
 * Обычно этот файл НЕ вставляют руками: в Google стоит Loader.gs, он сам скачивает этот код из main.
 * Вручную (запасной путь): script.google.com → проект → вставить этот файл → Развернуть → Новое развёртывание →
 * Веб-приложение, «Запуск от имени: я», «У кого есть доступ: все» → скопировать адрес веб-приложения.
 */

// Прежний пароль диспетчера (быстрый SHA-256). Действует, только пока в Админе не задан новый пароль:
// новый хранится на сервере (свойство ADMIN_PW, медленный хеш), в код он не попадает.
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
    REQ_IP = str(e.ip, 60);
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
  this.rows = this.rows || {};
  this.rows[name] = n;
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
    // Сначала пишем новые строки поверх старых, потом убираем лишний хвост: лист никогда не бывает пустым,
    // даже если Google оборвёт работу посередине.
    if (rows.length) sh.getRange(1, 1, rows.length, 2).setValues(rows);
    var old = (this.rows && this.rows[name]) || 0;
    if (old > rows.length) sh.getRange(rows.length + 1, 1, old - rows.length, 2).clearContent();
    this.rows[name] = rows.length;
  }
  this.dirty = {};
};
/** Новый номер записи. Номера удалённых записей не используются снова (иначе новому клиенту достанется чужая история оплат). */
Db.prototype.nextId = function (name) {
  var ids = Object.keys(this.table(name)).map(Number).filter(function (x) { return x > 0; });
  var props = PropertiesService.getScriptProperties(), key = 'seq_' + name;
  var n = Math.max(ids.length ? Math.max.apply(null, ids) : 0, Number(props.getProperty(key)) || 0, name === 'users' ? maxPaidUser(this) : 0) + 1;
  props.setProperty(key, String(n));
  return n;
};
/** Самый большой номер клиента в истории оплат: защищает и от уже удалённых до этого обновления. */
function maxPaidUser(db) {
  var pt = db.table('payments'), m = 0;
  for (var k in pt) m = Math.max(m, Number(pt[k].user_id) || 0);
  return m;
}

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

/** Логин-телефон к одному виду: «+7 (900) 111-22-33», «8900…» и «7900…» — это 7900…. Остальные логины — строчными. */
function normLogin(v) {
  var l = String(v == null ? '' : v).trim().toLowerCase(), d = l.replace(/[\s()\-]/g, '');
  if (!/^\+?\d{6,15}$/.test(d)) return l;
  d = d.replace('+', '');
  if (d.length === 11 && d.charAt(0) === '8') d = '7' + d.slice(1);
  else if (d.length === 10 && d.charAt(0) === '9') d = '7' + d;
  return d;
}
function cleanLogin(v) {
  var l = normLogin(v);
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
  var n = normLogin(login);
  for (var id in t) if (t[id].login === login || normLogin(t[id].login) === n) return t[id];
  return null;
}

// ---------- Приложение клиента ----------

function keyHash(b) {
  var k = String(b.key || '');
  if (!/^[0-9a-f]{32,128}$/.test(k)) fail('bad key');
  return sha256(k);
}

// Отметку «был на связи» пишем не чаще раза в 4 минуты: иначе каждый опрос приставки переписывал бы таблицу,
// и при сотне включённых ТВ сервер Google не успевал бы отвечать.
var SEEN_STEP = 4 * 60000;

function touchDevice(db, b) {
  var h = keyHash(b), t = db.table('devices'), d = t[h], ts = now(), isNew = !d;
  // Незнакомую приставку записываем в базу только после входа: иначе любой мог бы раздуть базу фальшивыми ключами.
  if (!d) d = { created: ts, user_id: null };
  var model = str(b.model, 100), ver = str(b.ver, 40), android = str(b.android, 20);
  var err = b.err != null ? str(b.err, 300) : (d.err || '');
  var changed = isNew || d.model !== model || d.ver !== ver || d.android !== android || (d.err || '') !== err || !(ts - (d.seen || 0) < SEEN_STEP);
  d.model = model; d.ver = ver; d.android = android;
  if ((d.err || '') !== err) { d.err = err; d.errAt = err ? ts : 0; }
  if (changed) d.seen = ts;
  if (changed && !isNew) saveDev(db, h, d);
  return { hash: h, d: d };
}
function saveDev(db, h, d) {
  if (!d.id) { d.id = db.nextId('devmap'); db.put('devmap', d.id, h); }
  db.put('devices', h, d);
}

function state(db, u) {
  var s = settings(db);
  if (!u) return { auth: false, settings: s, now: now() };
  if (!(now() - (u.seen || 0) < SEEN_STEP)) { u.seen = now(); db.put('users', u.id, u); }
  var c = ctl(u, db);
  // Приостановлен или срок кончился: ссылку плейлиста приставке не отдаём совсем. После оплаты вернётся сама.
  if (locked(u, s)) delete c.playlist;
  return { auth: true, login: u.login, ctl: c, settings: s, now: now() };
}
/** Так же, как считает приложение: пауза и экран оплаты всегда, конец срока — если клиент платный (+ льготные дни). */
function locked(u, s) {
  if (u.status === 'suspended' || u.status === 'pay') return true;
  if (u.bill === false || !(u.paidUntil > 0)) return false;
  var grace = ('graceDays' in s ? Number(s.graceDays) || 0 : 1) * 86400000;
  return now() > u.paidUntil + grace;
}

function hello(db, b) {
  var x = touchDevice(db, b);
  return state(db, x.d.user_id ? db.table('users')[x.d.user_id] : null);
}

// Подбор пароля: после 5 неверных попыток логин закрыт на 15 минут.
var FAIL_MAX = 5, FAIL_LOCK = 15 * 60000;

function checkFails(db, login) {
  var f = db.table('fails')[login];
  if (f && f.n >= FAIL_MAX && now() - f.at < FAIL_LOCK)
    fail('Слишком много неверных попыток. Попробуйте через ' + Math.max(1, Math.ceil((FAIL_LOCK - (now() - f.at)) / 60000)) + ' мин.', 429);
}
function addFail(db, login) {
  var t = db.table('fails'), f = t[login] || { n: 0, at: 0 };
  if (now() - f.at >= FAIL_LOCK) f.n = 0;
  f.n++; f.at = now();
  db.put('fails', login, f);
  // Старые записи об ошибках больше не нужны.
  if (Object.keys(t).length > 300) for (var k in t) if (now() - t[k].at >= FAIL_LOCK) db.del('fails', k);
}

// Перебор одного пароля по многим логинам: считаем ошибки с одного адреса (только на своём сервере, Google адрес не сообщает).
// Живёт в памяти сервера: после перезапуска счёт начинается заново, это не страшно.
var REQ_IP = '', IPS = {}, IP_MAX = 20, IP_WIN = 15 * 60000;
function ipBlocked() {
  var r = REQ_IP && IPS[REQ_IP];
  return !!(r && r.n >= IP_MAX && now() - r.at < IP_WIN);
}
function ipFail() {
  if (!REQ_IP) return;
  var r = IPS[REQ_IP];
  if (!r || now() - r.at >= IP_WIN) r = { n: 0, at: 0 };
  r.n++; r.at = now(); IPS[REQ_IP] = r;
  var keys = Object.keys(IPS);
  if (keys.length > 5000) keys.forEach(function (k) { if (now() - IPS[k].at >= IP_WIN) delete IPS[k]; });
}

/** Журнал «Не смогли войти» для диспетчера: последние 100 неудачных входов. */
function logFail(db, x, login, why) {
  var t = db.table('loginlog'), ts = now(), k = ts + '-' + Math.floor(Math.random() * 1e6);
  db.put('loginlog', k, { at: ts, login: str(login, 60), model: x.d.model || '', ver: x.d.ver || '', why: why, ip: REQ_IP });
  var keys = Object.keys(t).sort(function (a, b) { return t[a].at - t[b].at; });
  for (var i = 0; i < keys.length - 100; i++) db.del('loginlog', keys[i]);
}

/** Сколько приставок можно на один логин (диспетчер меняет в карточке клиента). */
function maxTv(u) { var n = Number(u.maxTv) || 1; return Math.max(1, Math.min(10, n)); }

/** Привязать приставку к клиенту с учётом лимита. Приставку, которая молчит больше 2 дней, место уступает новой. */
function bindDevice(db, x, u) {
  if (x.d.user_id === u.id) return;
  var dt = db.table('devices'), mine = [];
  for (var h in dt) if (dt[h].user_id === u.id && h !== x.hash) mine.push({ h: h, d: dt[h] });
  if (mine.length >= maxTv(u)) {
    mine.sort(function (a, b) { return (a.d.seen || 0) - (b.d.seen || 0); });
    var old = mine[0];
    if (now() - (old.d.seen || 0) < 2 * 86400000) {
      var phone = settings(db).phone;
      logFail(db, x, u.login, 'логин занят на другом ТВ'); db.flush();
      fail('Этот логин уже работает на другом телевизоре' + (maxTv(u) > 1 ? ' (можно ' + maxTv(u) + ')' : '') +
        '. Чтобы смотреть здесь, позвоните оператору' + (phone ? ': ' + phone : '') + '.', 409);
    }
    old.d.user_id = null; db.put('devices', old.h, old.d);
  }
  x.d.user_id = u.id; saveDev(db, x.hash, x.d);
}

function clientLogin(db, b) {
  var x = touchDevice(db, b);
  Utilities.sleep(300);
  var login = normLogin(b.login);
  if (ipBlocked()) { logFail(db, x, login, 'много ошибок с одного адреса — закрыт на 15 минут'); db.flush(); fail('Слишком много неверных попыток. Попробуйте через 15 мин.', 429); }
  try { checkFails(db, login); } catch (e) { logFail(db, x, login, 'закрыт на 15 минут после 5 ошибок'); db.flush(); throw e; }
  var u = findLogin(db, login);
  if (!u || hashPass(u.salt, String(b.password || '')) !== u.pass) {
    ipFail(); addFail(db, login); logFail(db, x, login, u ? 'неверный пароль' : 'нет такого логина'); db.flush();
    fail('Неверный логин или пароль', 403);
  }
  if (db.table('fails')[login]) db.del('fails', login);
  bindDevice(db, x, u);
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
  x.d.user_id = u.id; saveDev(db, x.hash, x.d);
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
  return sha256(adminPw().hash + ':' + sec);
}
function requireAdmin(b) { if (String(b.token || '') !== adminToken()) fail('login', 401); }

/** Пароль диспетчера: заданный в Админе (на сервере), иначе прежний из кода. */
function adminPw() {
  var v = PropertiesService.getScriptProperties().getProperty('ADMIN_PW');
  if (v) { try { var r = JSON.parse(v); if (r && r.hash) return r; } catch (x) { /* испорчен — прежний */ } }
  return { alg: 'sha', salt: ADMIN_SALT, hash: ADMIN_HASH };
}
/** Медленный хеш: подбирать пароль перебором бессмысленно. На своём сервере — PBKDF2, на Google — много раундов SHA-256. */
function slowHash(salt, p) {
  if (typeof Utilities.pbkdf2 === 'function') return { alg: 'pbkdf2', hash: Utilities.pbkdf2(p, salt, 150000) };
  var h = salt + p;
  for (var i = 0; i < 3000; i++) h = sha256(salt + h);
  return { alg: 'sha3000', hash: h };
}
function adminCheck(p) {
  var r = adminPw();
  if (r.alg === 'sha') return sha256(r.salt + p) === r.hash;
  var x = r.alg === 'pbkdf2' && typeof Utilities.pbkdf2 !== 'function' ? null : slowHash(r.salt, p);
  return !!x && x.alg === r.alg && x.hash === r.hash;
}

function adminLogin(db, b) {
  Utilities.sleep(400);
  // Блок по адресу: посторонний не может закрыть вход диспетчеру с другого адреса.
  var key = '*admin' + (REQ_IP ? ':' + REQ_IP : '');
  if (ipBlocked()) fail('Слишком много неверных попыток. Попробуйте через 15 мин.', 429);
  checkFails(db, key);
  if (!b.password || !adminCheck(String(b.password))) { ipFail(); addFail(db, key); db.flush(); fail('Неверный пароль', 403); }
  if (db.table('fails')[key]) db.del('fails', key);
  return { ok: true, token: adminToken(), oldPw: adminPw().alg === 'sha' };
}

/** Сменить пароль диспетчера. Все остальные входы (другие телефоны, браузеры) после этого закрываются. */
function adminPass(db, b) {
  if (!adminCheck(String(b.old || ''))) fail('Старый пароль неверный', 403);
  var p = String(b.password || '');
  if (p.length < 10) fail('Новый пароль — не меньше 10 символов');
  if (p.length > 100) fail('Слишком длинный пароль');
  var salt = newSalt() + newSalt(), h = slowHash(salt, p);
  var props = PropertiesService.getScriptProperties();
  props.setProperty('ADMIN_PW', JSON.stringify({ alg: h.alg, salt: salt, hash: h.hash, at: now() }));
  props.setProperty('ADMIN_SECRET', Utilities.getUuid() + Utilities.getUuid());
  jlog(db, 'Сменён пароль диспетчера', null);
  return { ok: true, token: adminToken() };
}
/** «Выйти на всех телефонах»: новый секрет — старые токены больше не подходят; этому телефону — новый токен. */
function adminLogoutAll(db) {
  PropertiesService.getScriptProperties().setProperty('ADMIN_SECRET', Utilities.getUuid() + Utilities.getUuid());
  jlog(db, 'Выход на всех телефонах', null);
  return { ok: true, token: adminToken() };
}

// ---------- Журнал действий диспетчера (последние 500) ----------
function jlog(db, what, u, from, to) {
  var t = db.table('journal'), ts = now();
  var e = { at: ts, what: what };
  if (u) { e.user_id = u.id; e.login = u.login; e.name = u.name || ''; }
  if (from != null) e.from = from;
  if (to != null) e.to = to;
  db.put('journal', ts + '-' + Math.floor(Math.random() * 1e6), e);
  var keys = Object.keys(t);
  if (keys.length > 520) keys.sort(function (a, b) { return t[a].at - t[b].at; }).slice(0, keys.length - 500).forEach(function (k) { db.del('journal', k); });
}
function journalList(db) {
  var t = db.table('journal');
  return Object.keys(t).map(function (k) { return t[k]; }).sort(function (a, b) { return b.at - a.at; }).slice(0, 300);
}

function userRow(u, db) {
  return { id: u.id, login: u.login, phone: u.phone || '', note: u.note || '', selfReg: !!u.selfReg, created: u.created || 0, seen: u.seen || 0, maxTv: maxTv(u), ctl: ctl(u, db) };
}

function listAll(db) {
  var users = Object.keys(db.table('users')).map(function (k) { return userRow(db.table('users')[k], db); })
    .sort(function (a, b) { return b.created - a.created; });
  var devs = [], dt = db.table('devices');
  var latest = '', vnum = function (v) { return String(v || '').split('.').reduce(function (a, x) { return a * 1000 + (parseInt(x, 10) || 0); }, 0); };
  for (var h in dt) {
    var d = dt[h];
    if (/^\d+\.\d+/.test(d.ver || '') && vnum(d.ver) > vnum(latest)) latest = d.ver;
    if (d.user_id) devs.push({ id: d.id, user_id: d.user_id, model: d.model || '', ver: d.ver || '', android: d.android || '', ip: '', created: d.created || 0, seen: d.seen || 0, err: d.err || '', errAt: d.errAt || 0 });
  }
  devs.sort(function (a, b) { return b.seen - a.seen; });
  var pt = db.table('payments');
  var pays = Object.keys(pt).map(function (k) { return pt[k]; }).sort(function (a, b) { return b.at - a.at; }).slice(0, 3000);
  var lt = db.table('loginlog'), fails = Object.keys(lt).map(function (k) { return lt[k]; }).sort(function (a, b) { return b.at - a.at; }).slice(0, 50);
  return { users: users, devices: devs, payments: pays, settings: settings(db), packs: packList(db), fails: fails, trash: trashList(db), sources: sourceList(db), journal: journalList(db), oldPw: adminPw().alg === 'sha', latestVer: latest, now: now() };
}

function mustUser(db, id) { var u = db.table('users')[String(Number(id) || 0)]; if (!u) fail('Клиент не найден', 404); return u; }

function create(db, b) {
  var login = cleanLogin(b.login), pass = checkPassword(b.password);
  if (findLogin(db, login)) fail('Такой логин уже занят', 409);
  var salt = newSalt();
  var u = { id: db.nextId('users'), login: login, salt: salt, pass: hashPass(salt, pass), name: str(b.name, 120), phone: str(b.phone, 40),
    note: str(b.note, 255), selfReg: false, created: now(), seen: 0, status: '', bill: true, paidUntil: 0, plan: '', price: null, msg: '', playlist: null };
  db.put('users', u.id, u);
  jlog(db, 'Новый клиент', u);
  return { ok: true, user: userRow(u, db) };
}

function save(db, b) {
  var u = mustUser(db, b.id), f = b.set || {};
  var was = { paidUntil: u.paidUntil || 0, price: u.price, status: u.status || '', bill: u.bill !== false, maxTv: maxTv(u), pl: JSON.stringify(u.playlist || null) };
  var lim = { name: 120, phone: 40, note: 255, msg: 255, plan: 40 };
  for (var k in lim) if (k in f) u[k] = str(f[k], lim[k]);
  if ('password' in f) { u.salt = newSalt(); u.pass = hashPass(u.salt, checkPassword(f.password)); }
  if ('status' in f) {
    if (['', 'active', 'suspended', 'pay'].indexOf(String(f.status)) < 0) fail('bad status');
    u.status = String(f.status);
  }
  if ('bill' in f) u.bill = !!f.bill;
  if ('maxTv' in f) u.maxTv = Math.max(1, Math.min(10, Math.round(Number(f.maxTv) || 1)));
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
  // Ручные правки срока, суммы, статуса и пароля — в журнал: деньги всегда сойдутся.
  var day = function (t) { return t ? new Date(t + 3 * 3600000).toISOString().slice(0, 10) : '—'; }; // дата по Москве
  if ((u.paidUntil || 0) !== was.paidUntil) jlog(db, 'Срок изменён вручную', u, day(was.paidUntil), day(u.paidUntil));
  if (u.price !== was.price) jlog(db, 'Сумма для QR', u, was.price == null ? '—' : was.price, u.price == null ? '—' : u.price);
  var stName = function (x) { return { '': 'обычный', active: 'работает', suspended: 'приостановлен', pay: 'экран оплаты' }[x] || x; };
  if ((u.status || '') !== was.status) jlog(db, 'Статус', u, stName(was.status), stName(u.status || ''));
  if ((u.bill !== false) !== was.bill) jlog(db, u.bill !== false ? 'Включена оплата' : 'Без оплаты (бесплатно)', u);
  if (maxTv(u) !== was.maxTv) jlog(db, 'Телевизоров на логин', u, was.maxTv, maxTv(u));
  if ('password' in f) jlog(db, 'Новый пароль клиента', u);
  if (JSON.stringify(u.playlist || null) !== was.pl) jlog(db, u.playlist ? 'Плейлист изменён' : 'Плейлист убран', u);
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
  var ts = now(), u_from = u.paidUntil || 0, until = addMonths(Math.max(ts, u_from), months);
  u.paidUntil = until; u.plan = PLANS[months]; u.status = 'active'; u.msg = ''; u.bill = true;
  db.put('users', u.id, u);
  var pid = db.nextId('payments');
  db.put('payments', pid, { id: pid, user_id: u.id, login: u.login, name: u.name || '', at: ts, months: months, plan: PLANS[months], amount: amount, until: until, from: u_from });
  jlog(db, 'Оплата ' + PLANS[months] + (amount ? ', ' + amount + ' ₽' : ''), u);
  return { ok: true, until: until };
}

/** Отменить ошибочную оплату: только последнюю у клиента, срок возвращается к прежнему. */
function payCancel(db, b) {
  var pt = db.table('payments'), p = pt[String(Number(b.pay) || 0)];
  if (!p || p.cancelled) fail('Оплата не найдена', 404);
  for (var k in pt) if (pt[k].user_id === p.user_id && !pt[k].cancelled && pt[k].at > p.at) fail('Отменить можно только последнюю оплату клиента');
  var u = db.table('users')[String(p.user_id)];
  if (u) {
    if (u.paidUntil === p.until) u.paidUntil = p.from != null ? p.from : Math.max(0, addMonths(p.until, -p.months));
    var prev = null;
    for (var j in pt) if (pt[j].user_id === p.user_id && pt[j].id !== p.id && !pt[j].cancelled && (!prev || pt[j].at > prev.at)) prev = pt[j];
    u.plan = prev ? prev.plan : '';
    db.put('users', u.id, u);
  }
  // Не стираем, а помечаем: в «Оплатах» видно, что оплата была и её отменили.
  p.cancelled = now();
  db.put('payments', p.id, p);
  jlog(db, 'Отменена оплата ' + p.plan + (p.amount ? ', ' + p.amount + ' ₽' : ''), u || { id: p.user_id, login: p.login, name: p.name });
  return { ok: true };
}

/** Копия всей базы (для файла в Админе). Пароли в ней только в виде хешей. */
function backup(db) {
  var r = { app: 'argeda-tv', ver: 1, at: now(), tables: {} };
  ['users', 'devices', 'devmap', 'payments', 'settings', 'packs', 'packv', 'trash', 'sources', 'journal'].forEach(function (n) { r.tables[n] = db.table(n); });
  return r;
}

/** Удалённый клиент 7 дней лежит в корзине: его можно вернуть вместе с плейлистом и сроком. */
var TRASH_DAYS = 7;
function deleteUser(db, b) {
  var u = mustUser(db, b.id), dt = db.table('devices');
  for (var h in dt) if (dt[h].user_id === u.id) { dt[h].user_id = null; db.put('devices', h, dt[h]); }
  db.put('trash', u.id, { user: u, at: now() });
  db.del('users', u.id);
  jlog(db, 'Клиент удалён в корзину', u);
  return { ok: true };
}
function undelete(db, b) {
  var t = db.table('trash')[String(Number(b.id) || 0)];
  if (!t) fail('В корзине нет такого клиента', 404);
  if (findLogin(db, t.user.login)) fail('Логин «' + t.user.login + '» уже занят другим клиентом');
  db.put('users', t.user.id, t.user);
  db.del('trash', t.user.id);
  jlog(db, 'Клиент возвращён из корзины', t.user);
  return { ok: true, user: userRow(t.user, db) };
}
// ---------- Плейлисты поставщика ----------
// Один плейлист поставщика (ссылка или Xtream-логин) можно продать нескольким клиентам: у поставщика он на N устройств.
// Ключ — нормализованная ссылка (его считает панель), здесь только то, что диспетчер задаёт сам.
function sourceList(db) {
  var t = db.table('sources');
  return Object.keys(t).map(function (k) { return t[k]; });
}
function srcSave(db, b) {
  var k = str(b.key, 2100);
  if (!k) fail('Нет ссылки');
  var s = db.table('sources')[k] || { key: k, created: now() };
  if ('name' in b) s.name = str(b.name, 80);
  if ('limit' in b) s.limit = Math.max(0, Math.min(100, Math.round(Number(b.limit) || 0)));
  if ('paidUntil' in b) s.paidUntil = Math.max(0, Math.round(Number(b.paidUntil) || 0));
  if ('note' in b) s.note = str(b.note, 255);
  if ('price' in b) s.price = Math.max(0, Math.round(Number(b.price) || 0));
  db.put('sources', k, s);
  return { ok: true, source: s };
}
function srcDelete(db, b) { db.del('sources', str(b.key, 2100)); return { ok: true }; }

function trashList(db) {
  var t = db.table('trash'), out = [];
  for (var k in t) {
    if (now() - t[k].at > TRASH_DAYS * 86400000) { db.del('trash', k); continue; }
    out.push({ id: t[k].user.id, login: t[k].user.login, name: t[k].user.name || '', at: t[k].at });
  }
  return out.sort(function (a, b) { return b.at - a.at; });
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
    case 'admin_login': return adminLogin(db, b);
    case 'admin_logout': return { ok: true };
  }
  requireAdmin(b);
  switch (a) {
    case 'admin_pass': return adminPass(db, b);
    case 'admin_logout_all': return adminLogoutAll(db);
    case 'list': return listAll(db);
    case 'create': return create(db, b);
    case 'save': return save(db, b);
    case 'extend': return extend(db, b);
    case 'delete': return deleteUser(db, b);
    case 'undelete': return undelete(db, b);
    case 'src_save': return srcSave(db, b);
    case 'src_delete': return srcDelete(db, b);
    case 'unbind': return unbind(db, b);
    case 'pay_cancel': return payCancel(db, b);
    case 'backup': return backup(db);
    case 'settings': return saveSettings(db, b);
    case 'pack_get': return packGet(db, b);
    case 'pack_save': return packSave(db, b);
    case 'pack_delete': return packDelete(db, b);
  }
  fail('unknown', 404);
}
