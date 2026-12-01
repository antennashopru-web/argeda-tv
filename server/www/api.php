<?php
/*
 * ARGEDA TV — сервер аккаунтов приставок и панели диспетчера.
 * Обычный PHP-хостинг (Beget): PHP 7.4+ и MySQL. Таблицы создаются сами при первом запросе.
 *
 * Приставка:  POST api.php?a=hello  {key, code, legacy, model, ver, android}
 *             → {code, ctl, settings, now}. key — секрет приставки (хранится на ней), на сервере только его хэш.
 * Панель:     POST api.php?a=login {password}, дальше по cookie: list, save, extend, delete, settings, logout.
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

function db(): PDO {
    static $pdo = null;
    global $CFG;
    if ($pdo) return $pdo;
    $pdo = new PDO('mysql:host=' . $CFG['db_host'] . ';dbname=' . $CFG['db_name'] . ';charset=utf8mb4', $CFG['db_user'], $CFG['db_pass'], [
        PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION,
        PDO::ATTR_DEFAULT_FETCH_MODE => PDO::FETCH_ASSOC,
        PDO::ATTR_EMULATE_PREPARES => false,
    ]);
    $pdo->exec("CREATE TABLE IF NOT EXISTS devices (
        id INT AUTO_INCREMENT PRIMARY KEY,
        code CHAR(6) NOT NULL UNIQUE,
        key_hash CHAR(64) NOT NULL UNIQUE,
        legacy TINYINT NOT NULL DEFAULT 0,
        model VARCHAR(100) NOT NULL DEFAULT '',
        ver VARCHAR(40) NOT NULL DEFAULT '',
        android VARCHAR(20) NOT NULL DEFAULT '',
        ip VARCHAR(45) NOT NULL DEFAULT '',
        created BIGINT NOT NULL DEFAULT 0,
        seen BIGINT NOT NULL DEFAULT 0,
        name VARCHAR(120) NOT NULL DEFAULT '',
        note VARCHAR(255) NOT NULL DEFAULT '',
        status VARCHAR(16) NOT NULL DEFAULT '',
        bill TINYINT NULL,
        paid_until BIGINT NOT NULL DEFAULT 0,
        plan VARCHAR(40) NOT NULL DEFAULT '',
        price INT NULL,
        msg VARCHAR(255) NOT NULL DEFAULT '',
        playlist TEXT NULL
    ) CHARACTER SET utf8mb4");
    $pdo->exec("CREATE TABLE IF NOT EXISTS payments (
        id INT AUTO_INCREMENT PRIMARY KEY,
        device_id INT NOT NULL,
        code CHAR(6) NOT NULL DEFAULT '',
        name VARCHAR(120) NOT NULL DEFAULT '',
        at BIGINT NOT NULL,
        months INT NOT NULL DEFAULT 0,
        plan VARCHAR(40) NOT NULL DEFAULT '',
        amount INT NOT NULL DEFAULT 0,
        until BIGINT NOT NULL DEFAULT 0,
        INDEX (at), INDEX (device_id)
    ) CHARACTER SET utf8mb4");
    $pdo->exec("CREATE TABLE IF NOT EXISTS settings (k VARCHAR(32) PRIMARY KEY, v TEXT NOT NULL) CHARACTER SET utf8mb4");
    return $pdo;
}

function nowMs(): int { return (int) round(microtime(true) * 1000); }

function body(): array {
    $j = json_decode(file_get_contents('php://input') ?: '{}', true);
    return is_array($j) ? $j : [];
}

function str($v, int $max): string { return mb_substr(trim((string) ($v ?? '')), 0, $max); }

/** Настройки диспетчера: телефон, QR, цены, напоминания. */
const SETTING_KEYS = ['phone', 'qr', 'payText', 'suspendText', 'p1', 'p2', 'p3', 'p12', 'remindDays', 'graceDays', 'needActivation'];
const NUM_SETTINGS = ['p1', 'p2', 'p3', 'p12', 'graceDays'];

function settings(): array {
    $r = [];
    foreach (db()->query('SELECT k, v FROM settings') as $row) {
        if (!in_array($row['k'], SETTING_KEYS, true)) continue;
        $v = $row['v'];
        if (in_array($row['k'], NUM_SETTINGS, true)) $v = (int) $v;
        if ($row['k'] === 'needActivation') $v = $v === '1';
        $r[$row['k']] = $v;
    }
    return $r;
}

/** То, что видит приставка о себе (без служебных полей). */
function ctl(array $d): array {
    $c = [];
    foreach (['name', 'status', 'plan', 'msg'] as $k) if ($d[$k] !== '') $c[$k] = $d[$k];
    if ($d['bill'] !== null) $c['bill'] = (bool) $d['bill'];
    if ((int) $d['paid_until'] > 0) $c['paidUntil'] = (int) $d['paid_until'];
    if ($d['price'] !== null) $c['price'] = (int) $d['price'];
    if ($d['playlist']) {
        $pl = json_decode($d['playlist'], true);
        if (is_array($pl)) $c['playlist'] = $pl;
    }
    return $c;
}

function newCode(string $want): string {
    $q = db()->prepare('SELECT 1 FROM devices WHERE code = ?');
    if (preg_match('/^\d{6}$/', $want)) {
        $q->execute([$want]);
        if (!$q->fetch()) return $want;
    }
    for ($i = 0; $i < 50; $i++) {
        $c = (string) random_int(100000, 999999);
        $q->execute([$c]);
        if (!$q->fetch()) return $c;
    }
    out(['error' => 'no free code'], 500);
}

// ---------- Приставка ----------

function hello(): void {
    $b = body();
    $key = (string) ($b['key'] ?? '');
    if (!preg_match('/^[0-9a-f]{32,128}$/', $key)) out(['error' => 'bad key'], 400);
    $hash = hash('sha256', $key);
    $pdo = db();
    $q = $pdo->prepare('SELECT * FROM devices WHERE key_hash = ?');
    $q->execute([$hash]);
    $d = $q->fetch();
    $t = nowMs();
    $info = [str($b['model'] ?? '', 100), str($b['ver'] ?? '', 40), str($b['android'] ?? '', 20), str($_SERVER['REMOTE_ADDR'] ?? '', 45)];
    if (!$d) {
        $code = newCode((string) ($b['code'] ?? ''));
        $ins = $pdo->prepare('INSERT INTO devices (code, key_hash, legacy, model, ver, android, ip, created, seen) VALUES (?,?,?,?,?,?,?,?,?)');
        $ins->execute(array_merge([$code, $hash, empty($b['legacy']) ? 0 : 1], $info, [$t, $t]));
        $q->execute([$hash]);
        $d = $q->fetch();
    } else {
        $pdo->prepare('UPDATE devices SET model = ?, ver = ?, android = ?, ip = ?, seen = ? WHERE id = ?')
            ->execute(array_merge($info, [$t, $d['id']]));
    }
    $set = settings();
    out(['code' => $d['code'], 'legacy' => (bool) $d['legacy'], 'ctl' => (object) ctl($d), 'settings' => (object) $set, 'now' => $t]);
}

// ---------- Панель диспетчера ----------

function startSession(): void {
    session_name('argeda_panel');
    session_set_cookie_params(['lifetime' => 60 * 86400, 'path' => '/', 'httponly' => true, 'samesite' => 'Strict',
        'secure' => !empty($_SERVER['HTTPS']) && $_SERVER['HTTPS'] !== 'off']);
    ini_set('session.gc_maxlifetime', (string) (60 * 86400));
    session_start();
}

function requireAdmin(): void {
    startSession();
    if (empty($_SESSION['admin'])) out(['error' => 'login'], 401);
    session_write_close();
}

function login(): void {
    global $CFG;
    startSession();
    usleep(400000); // перебор пароля медленный
    $p = (string) (body()['password'] ?? '');
    if ($p === '' || !password_verify($p, $CFG['admin_hash'])) out(['error' => 'Неверный пароль'], 403);
    session_regenerate_id(true);
    $_SESSION['admin'] = 1;
    out(['ok' => true]);
}

function deviceRow(array $d): array {
    return ['id' => (int) $d['id'], 'code' => $d['code'], 'legacy' => (bool) $d['legacy'], 'model' => $d['model'], 'ver' => $d['ver'],
        'android' => $d['android'], 'ip' => $d['ip'], 'created' => (int) $d['created'], 'seen' => (int) $d['seen'], 'note' => $d['note'], 'ctl' => (object) ctl($d)];
}

function listAll(): void {
    $devs = array_map('deviceRow', db()->query('SELECT * FROM devices ORDER BY seen DESC')->fetchAll());
    $pays = db()->query('SELECT id, device_id, code, name, at, months, plan, amount, until FROM payments ORDER BY at DESC LIMIT 2000')->fetchAll();
    foreach ($pays as &$p) foreach (['id', 'device_id', 'at', 'months', 'amount', 'until'] as $k) $p[$k] = (int) $p[$k];
    out(['devices' => $devs, 'payments' => $pays, 'settings' => (object) settings(), 'now' => nowMs()]);
}

function device(int $id): array {
    $q = db()->prepare('SELECT * FROM devices WHERE id = ?');
    $q->execute([$id]);
    $d = $q->fetch();
    if (!$d) out(['error' => 'Приставка не найдена'], 404);
    return $d;
}

/** Изменить поля приставки: имя, заметка, статус, плейлист, оплата вкл/выкл, сумма, дата, сообщение. */
function save(): void {
    $b = body();
    $d = device((int) ($b['id'] ?? 0));
    $f = $b['set'] ?? [];
    if (!is_array($f)) out(['error' => 'bad'], 400);
    $sets = [];
    $vals = [];
    foreach (['name' => 120, 'note' => 255, 'msg' => 255, 'plan' => 40] as $k => $max) {
        if (array_key_exists($k, $f)) { $sets[] = "$k = ?"; $vals[] = str($f[$k], $max); }
    }
    if (array_key_exists('status', $f)) {
        $s = (string) $f['status'];
        if (!in_array($s, ['', 'active', 'suspended', 'pay'], true)) out(['error' => 'bad status'], 400);
        $sets[] = 'status = ?'; $vals[] = $s;
    }
    if (array_key_exists('bill', $f)) { $sets[] = 'bill = ?'; $vals[] = $f['bill'] === null ? null : ($f['bill'] ? 1 : 0); }
    if (array_key_exists('price', $f)) { $sets[] = 'price = ?'; $vals[] = $f['price'] === null || $f['price'] === '' ? null : max(0, (int) $f['price']); }
    if (array_key_exists('paidUntil', $f)) { $sets[] = 'paid_until = ?'; $vals[] = max(0, (int) $f['paidUntil']); }
    if (array_key_exists('playlist', $f)) {
        $pl = $f['playlist'];
        if ($pl === null) { $sets[] = 'playlist = NULL'; }
        else {
            if (!is_array($pl)) out(['error' => 'bad playlist'], 400);
            $clean = ['type' => ($pl['type'] ?? '') === 'xtream' ? 'xtream' : 'm3u'];
            foreach (['name' => 80, 'url' => 2000, 'server' => 300, 'user' => 120, 'pass' => 120, 'epg' => 2000] as $k => $max) {
                $v = str($pl[$k] ?? '', $max);
                if ($v !== '') $clean[$k] = $v;
            }
            $sets[] = 'playlist = ?'; $vals[] = json_encode($clean, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES);
        }
    }
    if ($sets) {
        $vals[] = $d['id'];
        db()->prepare('UPDATE devices SET ' . implode(', ', $sets) . ' WHERE id = ?')->execute($vals);
    }
    out(['ok' => true, 'device' => deviceRow(device((int) $d['id']))]);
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
    $d = device((int) ($b['id'] ?? 0));
    $months = (int) ($b['months'] ?? 0);
    $plans = [1 => '1 месяц', 2 => '2 месяца', 3 => '3 месяца', 12 => '1 год'];
    if (!isset($plans[$months])) out(['error' => 'bad months'], 400);
    $set = settings();
    $amount = isset($b['amount']) && $b['amount'] !== '' ? max(0, (int) $b['amount']) : (int) ($set['p' . $months] ?? 0);
    $t = nowMs();
    $until = addMonths(max($t, (int) $d['paid_until']), $months);
    $pdo = db();
    $pdo->beginTransaction();
    $bill = $d['legacy'] && $d['bill'] === null ? 1 : $d['bill'];
    $pdo->prepare("UPDATE devices SET paid_until = ?, plan = ?, status = 'active', msg = '', bill = ? WHERE id = ?")
        ->execute([$until, $plans[$months], $bill, $d['id']]);
    $pdo->prepare('INSERT INTO payments (device_id, code, name, at, months, plan, amount, until) VALUES (?,?,?,?,?,?,?,?)')
        ->execute([$d['id'], $d['code'], $d['name'], $t, $months, $plans[$months], $amount, $until]);
    $pdo->commit();
    out(['ok' => true, 'until' => $until]);
}

function deleteDevice(): void {
    $d = device((int) (body()['id'] ?? 0));
    db()->prepare('DELETE FROM devices WHERE id = ?')->execute([$d['id']]);
    out(['ok' => true]);
}

function saveSettings(): void {
    $s = body()['settings'] ?? [];
    if (!is_array($s)) out(['error' => 'bad'], 400);
    $pdo = db();
    $up = $pdo->prepare('REPLACE INTO settings (k, v) VALUES (?, ?)');
    $del = $pdo->prepare('DELETE FROM settings WHERE k = ?');
    foreach (SETTING_KEYS as $k) {
        if (!array_key_exists($k, $s)) continue;
        $v = $s[$k];
        if ($v === null || $v === '') { $del->execute([$k]); continue; }
        if ($k === 'needActivation') $v = $v ? '1' : '0';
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
        case 'login': login(); break;
        case 'logout': startSession(); $_SESSION = []; session_destroy(); out(['ok' => true]); break;
        case 'list': requireAdmin(); listAll(); break;
        case 'save': requireAdmin(); save(); break;
        case 'extend': requireAdmin(); extend(); break;
        case 'delete': requireAdmin(); deleteDevice(); break;
        case 'settings': requireAdmin(); saveSettings(); break;
        default: out(['error' => 'unknown'], 404);
    }
} catch (Throwable $e) {
    error_log('argeda api: ' . $e->getMessage());
    out(['error' => 'server'], 500);
}
