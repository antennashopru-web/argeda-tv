// Проверка живого сервера аккаунтов: всё, что делает ARGEDA Админ, по шагам. Тестовый клиент и пакет удаляются в конце.
import { createHash, randomBytes } from 'node:crypto';
import { readFileSync } from 'node:fs';
const xml = readFileSync('admin/src/main/res/values/strings.xml', 'utf8');
const U = xml.match(/name="api_url"[^>]*>([^<]+)</)[1].trim();
const code = readFileSync('server/google/Code.gs', 'utf8');
const HASH = code.match(/ADMIN_HASH = '([0-9a-f]+)'/)[1];
const token = process.env.ADMIN_TOKEN || createHash('sha256').update(HASH + ':token').digest('hex');
const out = [];
async function call(a, body) {
  const r = await fetch(U + '?a=' + a, { method: 'POST', headers: { 'Content-Type': 'text/plain;charset=utf-8' }, body: JSON.stringify(body || {}), redirect: 'follow' });
  const t = await r.text();
  try { return JSON.parse(t); } catch { return { error: 'НЕ JSON: ' + t.slice(0, 120) }; }
}
const ok = (n, c, info = '') => out.push((c ? 'OK ' : 'FAIL ') + n + (info ? ' ' + info : ''));
const login = 'ci-e2e-' + randomBytes(3).toString('hex');
const key = randomBytes(32).toString('hex');
let uid = 0, pid = 0;
try {
  let r = await call('admin_login', { password: 'wrong-password' });
  ok('admin_login(wrong)', r.status === 403, r.error);
  r = await call('list', { token });
  ok('list', Array.isArray(r.users), r.error || `users=${r.users?.length} packs=${r.packs?.length} pays=${r.payments?.length} settings=${Object.keys(r.settings || {}).join(',')}`);
  if (r.users) out.push('LOGINS ' + r.users.map((u) => u.login + (u.ctl?.playlist ? '[pl]' : '') + (u.ctl?.paidUntil ? '[paid]' : '')).join(' '));
  r = await call('create', { token, login, password: '1234', name: 'CI проверка' });
  uid = r.user?.id; ok('create', !!uid, r.error);
  r = await call('save', { token, id: uid, set: { playlist: { type: 'm3u', url: 'http://example.com/pl.m3u', name: 'CI' }, status: 'active' } });
  ok('save playlist', r.user?.ctl?.playlist?.url === 'http://example.com/pl.m3u', r.error);
  r = await call('save', { token, id: uid, set: { paidUntil: Date.now() + 30 * 864e5 } });
  ok('save paidUntil', r.user?.ctl?.paidUntil > Date.now(), r.error);
  r = await call('extend', { token, id: 999999, months: 1 });
  ok('extend exists', r.error === 'Клиент не найден', r.error);
  r = await call('pack_save', { token, name: 'CI пакет', cats: [{ n: 'Эфирные', ch: ['Первый канал', 'Россия 1'] }] });
  pid = r.pack?.id; ok('pack_save', !!pid, r.error);
  if (pid) { r = await call('save', { token, id: uid, set: { playlist: { type: 'm3u', url: 'http://example.com/pl.m3u', pkg: pid } } }); ok('save pkg', r.user?.ctl?.playlist?.pkg === pid, r.error); }
  r = await call('login', { key, login, password: '1234', model: 'ci', ver: 'ci' });
  ok('client login', r.auth === true && !!r.ctl?.playlist, r.error || JSON.stringify(r.ctl).slice(0, 200));
  r = await call('hello', { key, model: 'ci', ver: 'ci' });
  ok('client hello', r.auth === true, r.error || ('promo=' + JSON.stringify(r.settings?.promo ?? null)));
  if (pid) { r = await call('pack', { key }); ok('client pack', r.pack?.cats?.[0]?.ch?.length === 2, r.error); }
  r = await call('settings', { token, settings: {} });
  ok('settings action', !!r.settings, r.error);
} catch (e) { out.push('EXCEPTION ' + e.message); }
finally {
  if (uid) { const r = await call('logout', { key }); await 0; const d = await call('delete', { token, id: uid }); ok('delete', d.ok, d.error); }
  if (pid) { const r = await call('pack_delete', { token, id: pid }); ok('pack_delete', r.ok, r.error); }
}
console.log(out.join('\n'));
console.log('::notice title=E2E::' + out.join(' | ').replace(/\n/g, ' '));
