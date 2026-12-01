<?php
/*
 * ARGEDA TV 2 — сервер аккаунтов клиентов и панели диспетчера (приложение «ARGEDA Админ» и веб-панель).
 * Обычный PHP-хостинг (Beget): PHP 7.4+ и MySQL. Таблицы создаются сами при первом запросе.
 *
 * Клиент (приложение ARGEDA TV 2). Приставка хранит свой секретный ключ key, на сервере — только его хэш.
 *   POST ?a=hello    {key, model, ver, android}                 → {auth, login, ctl, settings, now}
 *   POST ?a=login    {key, login, password, ...}                → то же; приставка привязывается к клиенту
 *   POST ?a=register {key, login, password, name, phone, ...}   → то же; новый клиент виден диспетчеру сразу
 *   POST ?a=logout   {key}
 * Диспетчер: POST ?a=admin_login {password}, дальше по cookie: list, create, save, extend, delete, unbind, settings, admin_logout.
 */

declare(strict_types=1);
header('Content-Type: application/json; charset=utf-8');
header('Cache-Control: no-store');

$cfgFile = __DIR__ . '/config.php';
if (!is_file($cfgFile)) out(['error' => 'not configured'], 503);
$CFG = require $cfgFile; // ['db_host','db_name','db_user','db_pass','admin_hash']

function out($data, int $code = 200): void {
    http_response_code($code);
    echo json_encode($data, JSON_UNESCAPED_UNICODE);
    exit;
}

function fail(string $msg, int $code = 400): void { out(['error' => $msg], $code); }

function db(): PDO {
    static $pdo = null;
    global $CFG;
    if ($pdo) return $pdo;
    $pdo = new PDO('mysql:host=' . $CFG['db_host'] . ';dbname=' . $CFG['db_name'] . ';charset=utf8mb4', $CFG['db_user'], $CFG['db_pass'], [
        PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION,
        PDO::ATTR_DEFAULT_FETCH_MODE => PDO::FETCH_ASSOC,
        PDO::ATTR_EMULATE_PREPARES => false,
    ]);
    $pdo->exec("CREATE TABLE IF NOT EXISTS users (
        id INT AUTO_INCREMENT PRIMARY KEY,
        login VARCHAR(40) NOT NULL UNIQUE,
        pass_hash VARCHAR(255) NOT NULL,
        name VARCHAR(120) NOT NULL DEFAULT '',
        phone VARCHAR(40) NOT NULL DEFAULT '',
        note VARCHAR(255) NOT NULL DEFAULT '',
        self_reg TINYINT NOT NULL DEFAULT 0,
        created BIGINT NOT NULL DEFAULT 0,
        seen BIGINT NOT NULL DEFAULT 0,
        status VARCHAR(16) NOT NULL DEFAULT '',
        bill TINYINT NOT NULL DEFAULT 1,
        paid_until BIGINT NOT NULL DEFAULT 0,
        plan VARCHAR(40) NOT NULL DEFAULT '',
        price INT NULL,
        msg VARCHAR(255) NOT NULL DEFAULT '',
        playlist TEXT NULL
    ) CHARACTER SET utf8mb4");
    $pdo->exec("CREATE TABLE IF NOT EXISTS devices (
        id INT AUTO_INCREMENT PRIMARY KEY,
        key_hash CHAR(64) NOT NULL UNIQUE,
        user_id INT NULL,
        model VARCHAR(100) NOT NULL DEFAULT '',
        ver VARCHAR(40) NOT NULL DEFAULT '',
        android VARCHAR(20) NOT NULL DEFAULT '',
        ip VARCHAR(45) NOT NULL DEFAULT '',
        created BIGINT NOT NULL DEFAULT 0,
        seen BIGINT NOT NULL DEFAULT 0,
        INDEX (user_id)
    ) CHARACTER SET utf8mb4");
    $pdo->exec("CREATE TABLE IF NOT EXISTS payments (
        id INT AUTO_INCREMENT PRIMARY KEY,
        user_id INT NOT NULL,
        login VARCHAR(40) NOT NULL DEFAULT '',
        name VARCHAR(120) NOT NULL DEFAULT '',
        at BIGINT NOT NULL,
        months INT NOT NULL DEFAULT 0,
        plan VARCHAR(40) NOT NULL DEFAULT '',
        amount INT NOT NULL DEFAULT 0,
        until BIGINT NOT NULL DEFAULT 0,
        INDEX (at), INDEX (user_id)
    ) CHARACTER SET utf8mb4");
    $pdo->exec("CREATE TABLE IF NOT EXISTS packs (
        id INT AUTO_INCREMENT PRIMARY KEY,
        name VARCHAR(60) NOT NULL DEFAULT '',
        src TEXT NULL,
        updated BIGINT NOT NULL DEFAULT 0,
        count INT NOT NULL DEFAULT 0,
        ncats INT NOT NULL DEFAULT 0,
        cats MEDIUMTEXT NOT NULL
    ) CHARACTER SET utf8mb4");
    $pdo->exec("CREATE TABLE IF NOT EXISTS settings (k VARCHAR(32) PRIMARY KEY, v TEXT NOT NULL) CHARACTER SET utf8mb4");
    return $pdo;
}

function nowMs(): int { return (int) round(microtime(true) * 1000); }

function body(): array {
    static $b = null;
    if ($b === null) {
        $j = json_decode(file_get_contents('php://input') ?: '{}', true);
        $b = is_array($j) ? $j : [];
    }
    return $b;
}

function str($v, int $max): string { return mb_substr(trim((string) ($v ?? '')), 0, $max); }

/** Настройки диспетчера: телефон, QR, цены, тексты, напоминания. */
const SETTING_KEYS = ['phone', 'qr', 'payText', 'suspendText', 'waitText', 'p1', 'p2', 'p3', 'p12', 'remindDays', 'graceDays', 'noSignup', 'promo', 'ad'];
const NUM_SETTINGS = ['p1', 'p2', 'p3', 'p12', 'graceDays'];

function settings(): array {
    $r = [];
    foreach (db()->query('SELECT k, v FROM settings') as $row) {
        if (!in_array($row['k'], SETTING_KEYS, true)) continue;
        $v = $row['v'];
        if (in_array($row['k'], NUM_SETTINGS, true)) $v = (int) $v;
        if ($row['k'] === 'noSignup') $v = $v === '1';
        $r[$row['k']] = $v;
    }
    return $r;
}

/** То, что видит приложение клиента о своём аккаунте. */
function ctl(array $u): array {
    $c = [];
    foreach (['name', 'status', 'plan', 'msg'] as $k) if ($u[$k] !== '') $c[$k] = $u[$k];
    $c['bill'] = (bool) $u['bill'];
    if ((int) $u['paid_until'] > 0) $c['paidUntil'] = (int) $u['paid_until'];
    if ($u['price'] !== null) $c['price'] = (int) $u['price'];
    if ($u['playlist']) {
        $pl = json_decode($u['playlist'], true);
        if (is_array($pl)) {
            // Пакет каналов: приставке нужна только версия, каналы она скачивает отдельно (a=pack).
            if (!empty($pl['pkg'])) {
                $q = db()->prepare('SELECT updated FROM packs WHERE id = ?');
                $q->execute([(int) $pl['pkg']]);
                $v = $q->fetchColumn();
                if ($v !== false) $pl['pkgV'] = (int) $v; else unset($pl['pkg']);
            }
            $c['playlist'] = $pl;
        }
    }
    return $c;
}

function cleanLogin($v): string {
    $l = mb_strtolower(trim((string) ($v ?? '')));
    if (!preg_match('/^[a-z0-9._-]{3,40}$/u', $l) && !preg_match('/^\+?\d{6,15}$/', $l)) {
        fail('Логин: от 3 символов, латинские буквы, цифры, точка, дефис (или номер телефона)');
    }
    return $l;
}

function checkPassword($v): string {
    $p = (string) ($v ?? '');
    if (mb_strlen($p) < 4) fail('Пароль — не меньше 4 символов');
    if (mb_strlen($p) > 100) fail('Слишком длинный пароль');
    return $p;
}

// ---------- Приложение клиента ----------

function deviceKeyHash(): string {
    $key = (string) (body()['key'] ?? '');
    if (!preg_match('/^[0-9a-f]{32,128}$/', $key)) fail('bad key');
    return hash('sha256', $key);
}

/** Найти или завести запись приставки и отметить, что она на связи. */
function touchDevice(): array {
    $b = body();
    $hash = deviceKeyHash();
    $t = nowMs();
    $info = [str($b['model'] ?? '', 100), str($b['ver'] ?? '', 40), str($b['android'] ?? '', 20), str($_SERVER['REMOTE_ADDR'] ?? '', 45)];
    $q = db()->prepare('SELECT * FROM devices WHERE key_hash = ?');
    $q->execute([$hash]);
    $d = $q->fetch();
    if (!$d) {
        db()->prepare('INSERT INTO devices (key_hash, model, ver, android, ip, created, seen) VALUES (?,?,?,?,?,?,?)')
            ->execute(array_merge([$hash], $info, [$t, $t]));
        $q->execute([$hash]);
        return $q->fetch();
    }
    db()->prepare('UPDATE devices SET model = ?, ver = ?, android = ?, ip = ?, seen = ? WHERE id = ?')->execute(array_merge($info, [$t, $d['id']]));
    return $d;
}

function user(int $id): ?array {
    $q = db()->prepare('SELECT * FROM users WHERE id = ?');
    $q->execute([$id]);
    return $q->fetch() ?: null;
}

function state(?array $u): void {
    $t = nowMs();
    if (!$u) out(['auth' => false, 'settings' => (object) publicSettings(), 'now' => $t]);
    db()->prepare('UPDATE users SET seen = ? WHERE id = ?')->execute([$t, $u['id']]);
    out(['auth' => true, 'login' => $u['login'], 'ctl' => (object) ctl($u), 'settings' => (object) publicSettings(), 'now' => $t]);
}

function publicSettings(): array {
    $s = settings();
    return $s;
}

function hello(): void {
    $d = touchDevice();
    state($d['user_id'] ? user((int) $d['user_id']) : null);
}

function clientLogin(): void {
    $b = body();
    $d = touchDevice();
    usleep(300000); // перебор паролей медленный
    $login = mb_strtolower(trim((string) ($b['login'] ?? '')));
    $q = db()->prepare('SELECT * FROM users WHERE login = ?');
    $q->execute([$login]);
    $u = $q->fetch();
    if (!$u || !password_verify((string) ($b['password'] ?? ''), $u['pass_hash'])) fail('Неверный логин или пароль', 403);
    db()->prepare('UPDATE devices SET user_id = ? WHERE id = ?')->execute([$u['id'], $d['id']]);
    state($u);
}

function register(): void {
    $b = body();
    if (!empty(settings()['noSignup'])) fail('Регистрация закрыта. Получите логин и пароль у оператора', 403);
    $d = touchDevice();
    $login = cleanLogin($b['login'] ?? '');
    $pass = checkPassword($b['password'] ?? '');
    $q = db()->prepare('SELECT 1 FROM users WHERE login = ?');
    $q->execute([$login]);
    if ($q->fetch()) fail('Такой логин уже занят, придумайте другой', 409);
    $t = nowMs();
    db()->prepare('INSERT INTO users (login, pass_hash, name, phone, self_reg, created, seen) VALUES (?,?,?,?,1,?,?)')
        ->execute([$login, password_hash($pass, PASSWORD_DEFAULT), str($b['name'] ?? '', 120), str($b['phone'] ?? '', 40), $t, $t]);
    $id = (int) db()->lastInsertId();
    db()->prepare('UPDATE devices SET user_id = ? WHERE id = ?')->execute([$id, $d['id']]);
    state(user($id));
}

function clientLogout(): void {
    db()->prepare('UPDATE devices SET user_id = NULL WHERE key_hash = ?')->execute([deviceKeyHash()]);
    out(['ok' => true]);
}

// ---------- Диспетчер ----------

function startSession(): void {
    session_name('argeda_panel');
    session_set_cookie_params(['lifetime' => 90 * 86400, 'path' => '/', 'httponly' => true, 'samesite' => 'Strict',
        'secure' => !empty($_SERVER['HTTPS']) && $_SERVER['HTTPS'] !== 'off']);
    ini_set('session.gc_maxlifetime', (string) (90 * 86400));
    session_start();
}

function adminToken(): string {
    global $CFG;
    return hash('sha256', $CFG['admin_hash'] . ':token');
}

/** Диспетчер вошёл: по cookie (браузер) или по токену из ответа admin_login (приложение «ARGEDA Админ»). */
function requireAdmin(): void {
    $t = (string) (body()['token'] ?? '');
    if ($t !== '' && hash_equals(adminToken(), $t)) return;
    startSession();
    if (empty($_SESSION['admin'])) fail('login', 401);
    session_write_close();
}

function adminLogin(): void {
    global $CFG;
    startSession();
    usleep(400000);
    $p = (string) (body()['password'] ?? '');
    if ($p === '' || !password_verify($p, $CFG['admin_hash'])) fail('Неверный пароль', 403);
    session_regenerate_id(true);
    $_SESSION['admin'] = 1;
    out(['ok' => true, 'token' => adminToken()]);
}

function userRow(array $u): array {
    return ['id' => (int) $u['id'], 'login' => $u['login'], 'phone' => $u['phone'], 'note' => $u['note'], 'selfReg' => (bool) $u['self_reg'],
        'created' => (int) $u['created'], 'seen' => (int) $u['seen'], 'ctl' => (object) ctl($u)];
}

function listAll(): void {
    $users = array_map('userRow', db()->query('SELECT * FROM users ORDER BY created DESC')->fetchAll());
    $devs = db()->query('SELECT id, user_id, model, ver, android, ip, created, seen FROM devices WHERE user_id IS NOT NULL ORDER BY seen DESC')->fetchAll();
    foreach ($devs as &$d) foreach (['id', 'user_id', 'created', 'seen'] as $k) $d[$k] = (int) $d[$k];
    $pays = db()->query('SELECT id, user_id, login, name, at, months, plan, amount, until FROM payments ORDER BY at DESC LIMIT 3000')->fetchAll();
    foreach ($pays as &$p) foreach (['id', 'user_id', 'at', 'months', 'amount', 'until'] as $k) $p[$k] = (int) $p[$k];
    out(['users' => $users, 'devices' => $devs, 'payments' => $pays, 'settings' => (object) settings(), 'packs' => packList(), 'now' => nowMs()]);
}

// ---------- Пакеты каналов (тот же протокол, что в google/Code.gs) ----------

function packUsers(): array {
    $used = [];
    foreach (db()->query('SELECT playlist FROM users WHERE playlist IS NOT NULL') as $r) {
        $pl = json_decode($r['playlist'], true);
        if (is_array($pl) && !empty($pl['pkg'])) $used[(int) $pl['pkg']] = ($used[(int) $pl['pkg']] ?? 0) + 1;
    }
    return $used;
}

function packList(): array {
    $used = packUsers();
    $r = [];
    foreach (db()->query('SELECT id, name, updated, count, ncats FROM packs ORDER BY name') as $p) {
        $r[] = ['id' => (int) $p['id'], 'name' => $p['name'], 'updated' => (int) $p['updated'], 'count' => (int) $p['count'], 'cats' => (int) $p['ncats'], 'users' => $used[(int) $p['id']] ?? 0];
    }
    return $r;
}

function packRow(int $id): ?array {
    $q = db()->prepare('SELECT * FROM packs WHERE id = ?');
    $q->execute([$id]);
    $p = $q->fetch();
    if (!$p) return null;
    return ['id' => (int) $p['id'], 'name' => $p['name'], 'src' => (string) $p['src'], 'updated' => (int) $p['updated'], 'cats' => json_decode($p['cats'], true) ?: []];
}

function packGet(): void {
    $p = packRow((int) (body()['id'] ?? 0));
    if (!$p) fail('Пакет не найден', 404);
    out(['ok' => true, 'pack' => $p]);
}

function packSave(): void {
    $b = body();
    $name = str($b['name'] ?? '', 60);
    if ($name === '') fail('Введите название пакета');
    $cats = [];
    $count = 0;
    $seen = [];
    foreach ((is_array($b['cats'] ?? null) ? $b['cats'] : []) as $c) {
        $n = str($c['n'] ?? '', 60);
        if ($n === '') continue;
        $ch = [];
        foreach ((is_array($c['ch'] ?? null) ? $c['ch'] : []) as $x) {
            $v = str($x, 120);
            $k = mb_strtolower($v);
            if ($v !== '' && !isset($seen[$k])) { $seen[$k] = 1; $ch[] = $v; }
        }
        if ($ch) { $cats[] = ['n' => $n, 'ch' => $ch]; $count += count($ch); }
    }
    if (!$count) fail('В пакете нет каналов');
    $id = (int) ($b['id'] ?? 0);
    $json = json_encode($cats, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES);
    $t = nowMs();
    if ($id) {
        if (!packRow($id)) fail('Пакет не найден', 404);
        db()->prepare('UPDATE packs SET name = ?, src = ?, updated = ?, count = ?, ncats = ?, cats = ? WHERE id = ?')
            ->execute([$name, str($b['src'] ?? '', 2000), $t, $count, count($cats), $json, $id]);
    } else {
        db()->prepare('INSERT INTO packs (name, src, updated, count, ncats, cats) VALUES (?,?,?,?,?,?)')
            ->execute([$name, str($b['src'] ?? '', 2000), $t, $count, count($cats), $json]);
        $id = (int) db()->lastInsertId();
    }
    out(['ok' => true, 'pack' => packRow($id), 'packs' => packList()]);
}

function packDelete(): void {
    $id = (int) (body()['id'] ?? 0);
    $n = packUsers()[$id] ?? 0;
    if ($n) fail('Пакет подключён у клиентов: ' . $n . '. Сначала выберите им другой пакет');
    db()->prepare('DELETE FROM packs WHERE id = ?')->execute([$id]);
    out(['ok' => true, 'packs' => packList()]);
}

/** Приставка скачивает свой пакет каналов, когда в hello поменялась его версия (pkgV). */
function clientPack(): void {
    $d = touchDevice();
    $u = $d['user_id'] ? user((int) $d['user_id']) : null;
    if (!$u) fail('login', 401);
    $pl = $u['playlist'] ? json_decode($u['playlist'], true) : null;
    $p = is_array($pl) && !empty($pl['pkg']) ? packRow((int) $pl['pkg']) : null;
    if ($p) unset($p['src']);
    out(['ok' => true, 'pack' => $p]);
}

function mustUser(int $id): array {
    $u = user($id);
    if (!$u) fail('Клиент не найден', 404);
    return $u;
}

function create(): void {
    $b = body();
    $login = cleanLogin($b['login'] ?? '');
    $pass = checkPassword($b['password'] ?? '');
    $q = db()->prepare('SELECT 1 FROM users WHERE login = ?');
    $q->execute([$login]);
    if ($q->fetch()) fail('Такой логин уже занят', 409);
    db()->prepare('INSERT INTO users (login, pass_hash, name, phone, note, created) VALUES (?,?,?,?,?,?)')
        ->execute([$login, password_hash($pass, PASSWORD_DEFAULT), str($b['name'] ?? '', 120), str($b['phone'] ?? '', 40), str($b['note'] ?? '', 255), nowMs()]);
    out(['ok' => true, 'user' => userRow(user((int) db()->lastInsertId()))]);
}

/** Изменить клиента: имя, телефон, заметка, пароль, статус, плейлист, оплата вкл/выкл, сумма, дата, сообщение. */
function save(): void {
    $b = body();
    $u = mustUser((int) ($b['id'] ?? 0));
    $f = $b['set'] ?? [];
    if (!is_array($f)) fail('bad');
    $sets = [];
    $vals = [];
    foreach (['name' => 120, 'phone' => 40, 'note' => 255, 'msg' => 255, 'plan' => 40] as $k => $max) {
        if (array_key_exists($k, $f)) { $sets[] = "$k = ?"; $vals[] = str($f[$k], $max); }
    }
    if (array_key_exists('password', $f)) { $sets[] = 'pass_hash = ?'; $vals[] = password_hash(checkPassword($f['password']), PASSWORD_DEFAULT); }
    if (array_key_exists('status', $f)) {
        $s = (string) $f['status'];
        if (!in_array($s, ['', 'active', 'suspended', 'pay'], true)) fail('bad status');
        $sets[] = 'status = ?'; $vals[] = $s;
    }
    if (array_key_exists('bill', $f)) { $sets[] = 'bill = ?'; $vals[] = $f['bill'] ? 1 : 0; }
    if (array_key_exists('price', $f)) { $sets[] = 'price = ?'; $vals[] = $f['price'] === null || $f['price'] === '' ? null : max(0, (int) $f['price']); }
    if (array_key_exists('paidUntil', $f)) { $sets[] = 'paid_until = ?'; $vals[] = max(0, (int) $f['paidUntil']); }
    if (array_key_exists('playlist', $f)) {
        $pl = $f['playlist'];
        if ($pl === null) { $sets[] = 'playlist = NULL'; }
        else {
            if (!is_array($pl)) fail('bad playlist');
            $clean = ['type' => ($pl['type'] ?? '') === 'xtream' ? 'xtream' : 'm3u'];
            foreach (['name' => 80, 'url' => 2000, 'server' => 300, 'user' => 120, 'pass' => 120, 'epg' => 2000] as $k => $max) {
                $v = str($pl[$k] ?? '', $max);
                if ($v !== '') $clean[$k] = $v;
            }
            $pid = (int) ($pl['pkg'] ?? 0);
            if ($pid) {
                $q = db()->prepare('SELECT 1 FROM packs WHERE id = ?');
                $q->execute([$pid]);
                if (!$q->fetch()) fail('Пакет каналов не найден', 404);
                $clean['pkg'] = $pid;
            }
            $sets[] = 'playlist = ?'; $vals[] = json_encode($clean, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES);
        }
    }
    if ($sets) {
        $vals[] = $u['id'];
        db()->prepare('UPDATE users SET ' . implode(', ', $sets) . ' WHERE id = ?')->execute($vals);
    }
    out(['ok' => true, 'user' => userRow(mustUser((int) $u['id']))]);
}

function addMonths(int $ms, int $n): int {
    $dt = (new DateTime('@' . intdiv($ms, 1000)))->setTimezone(new DateTimeZone('Europe/Moscow'));
    $day = (int) $dt->format('j');
    $dt->modify('first day of this month')->modify("+$n month");
    $dt->setDate((int) $dt->format('Y'), (int) $dt->format('n'), min($day, (int) $dt->format('t')));
    return $dt->getTimestamp() * 1000 + $ms % 1000;
}

/** Клиент оплатил: срок добавляется к текущей дате окончания (или к сегодня, если срок уже прошёл). */
function extend(): void {
    $b = body();
    $u = mustUser((int) ($b['id'] ?? 0));
    $months = (int) ($b['months'] ?? 0);
    $plans = [1 => '1 месяц', 2 => '2 месяца', 3 => '3 месяца', 12 => '1 год'];
    if (!isset($plans[$months])) fail('bad months');
    $set = settings();
    $amount = isset($b['amount']) && $b['amount'] !== '' && $b['amount'] !== null ? max(0, (int) $b['amount']) : (int) ($set['p' . $months] ?? 0);
    $t = nowMs();
    $until = addMonths(max($t, (int) $u['paid_until']), $months);
    $pdo = db();
    $pdo->beginTransaction();
    $pdo->prepare("UPDATE users SET paid_until = ?, plan = ?, status = 'active', msg = '', bill = 1 WHERE id = ?")
        ->execute([$until, $plans[$months], $u['id']]);
    $pdo->prepare('INSERT INTO payments (user_id, login, name, at, months, plan, amount, until) VALUES (?,?,?,?,?,?,?,?)')
        ->execute([$u['id'], $u['login'], $u['name'], $t, $months, $plans[$months], $amount, $until]);
    $pdo->commit();
    out(['ok' => true, 'until' => $until]);
}

/** Удалить клиента: его приставки выходят из аккаунта, история оплат остаётся. */
function deleteUser(): void {
    $u = mustUser((int) (body()['id'] ?? 0));
    db()->prepare('UPDATE devices SET user_id = NULL WHERE user_id = ?')->execute([$u['id']]);
    db()->prepare('DELETE FROM users WHERE id = ?')->execute([$u['id']]);
    out(['ok' => true]);
}

/** Выкинуть одну приставку из аккаунта (на ней снова экран входа). */
function unbind(): void {
    db()->prepare('UPDATE devices SET user_id = NULL WHERE id = ?')->execute([(int) (body()['device'] ?? 0)]);
    out(['ok' => true]);
}

function saveSettings(): void {
    $s = body()['settings'] ?? [];
    if (!is_array($s)) fail('bad');
    $pdo = db();
    $up = $pdo->prepare('REPLACE INTO settings (k, v) VALUES (?, ?)');
    $del = $pdo->prepare('DELETE FROM settings WHERE k = ?');
    foreach (SETTING_KEYS as $k) {
        if (!array_key_exists($k, $s)) continue;
        $v = $s[$k];
        if ($v === null || $v === '') { $del->execute([$k]); continue; }
        if ($k === 'noSignup') $v = $v ? '1' : '0';
        elseif (in_array($k, NUM_SETTINGS, true)) $v = (string) max(0, (int) $v);
        else $v = str($v, 1000);
        $up->execute([$k, $v]);
    }
    out(['ok' => true, 'settings' => (object) settings()]);
}

// ---------- Маршруты ----------

if ($_SERVER['REQUEST_METHOD'] !== 'POST') out(['ok' => true, 'service' => 'argeda-tv']);
try {
    switch ($_GET['a'] ?? '') {
        case 'hello': hello(); break;
        case 'login': clientLogin(); break;
        case 'register': register(); break;
        case 'logout': clientLogout(); break;
        case 'pack': clientPack(); break;
        case 'admin_login': adminLogin(); break;
        case 'admin_logout': startSession(); $_SESSION = []; session_destroy(); out(['ok' => true]); break;
        case 'list': requireAdmin(); listAll(); break;
        case 'create': requireAdmin(); create(); break;
        case 'save': requireAdmin(); save(); break;
        case 'extend': requireAdmin(); extend(); break;
        case 'delete': requireAdmin(); deleteUser(); break;
        case 'unbind': requireAdmin(); unbind(); break;
        case 'settings': requireAdmin(); saveSettings(); break;
        case 'pack_get': requireAdmin(); packGet(); break;
        case 'pack_save': requireAdmin(); packSave(); break;
        case 'pack_delete': requireAdmin(); packDelete(); break;
        default: fail('unknown', 404);
    }
} catch (Throwable $e) {
    error_log('argeda api: ' . $e->getMessage());
    out(['error' => 'Ошибка сервера'], 500);
}
