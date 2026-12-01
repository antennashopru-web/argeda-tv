/*
 * ARGEDA TV — сервер-загрузчик. Вставляется в Google Apps Script ОДИН раз.
 * Сам берёт свежий код сервера (server/google/Code.gs) из GitHub раз в 10 минут,
 * поэтому сервер обновляется вместе с приложениями — вручную больше ничего вставлять не нужно.
 * Если GitHub недоступен, работает последний скачанный код (он хранится в свойствах скрипта).
 */
var ARGEDA_SRC = 'https://raw.githubusercontent.com/antennashopru-web/argeda-tv/main/server/google/Code.gs';

function doGet(e) { return argedaServer_().doGet(e); }
function doPost(e) { return argedaServer_().doPost(e); }

function argedaServer_() {
  var props = PropertiesService.getScriptProperties(), cache = CacheService.getScriptCache();
  var code = cache.get('argeda_code');
  if (!code) {
    try {
      var r = UrlFetchApp.fetch(ARGEDA_SRC + '?t=' + Date.now(), { muteHttpExceptions: true });
      var t = r.getResponseCode() === 200 ? r.getContentText() : '';
      if (t.indexOf('function route(') >= 0 && argedaBuild_(t)) {
        code = t;
        if (code !== argedaSaved_(props)) argedaSave_(props, code);
      }
    } catch (x) { console.warn('GitHub недоступен: ' + x); }
    if (!code) code = argedaSaved_(props);
    if (!code) throw new Error('Нет кода сервера: GitHub недоступен и ничего не сохранено');
    try { cache.put('argeda_code', code, 600); } catch (x) {}
  }
  return argedaBuild_(code);
}

function argedaBuild_(code) {
  try { return new Function(code + '\nreturn { doGet: doGet, doPost: doPost };')(); } catch (x) { console.error(x); return null; }
}

// Свойство скрипта вмещает 9 КБ — храним код кусками.
function argedaSaved_(props) {
  var n = Number(props.getProperty('argeda_code_n')) || 0, s = '';
  for (var i = 0; i < n; i++) s += props.getProperty('argeda_code_' + i) || '';
  return s;
}
function argedaSave_(props, code) {
  var parts = {}, n = 0;
  for (var i = 0; i < code.length; i += 8000) parts['argeda_code_' + (n++)] = code.slice(i, i + 8000);
  parts.argeda_code_n = String(n);
  props.setProperties(parts);
}
