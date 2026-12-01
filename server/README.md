# Сервер аккаунтов ARGEDA TV

`www/` выкладывается на PHP-хостинг (Beget) workflow `.github/workflows/server.yml`.

- `www/api.php` — API для ARGEDA TV 2 (вход/регистрация клиента, `?a=hello` раз в минуту) и для панели диспетчера (вход по паролю).
- `www/panel/` — панель диспетчера: открывается в приложении «ARGEDA Админ» (модуль `admin/`: панель встроена в APK, адрес сервера — `admin/src/main/res/values/strings.xml` → `api_url`) и в браузере.
- `config.php` создаётся при выкладке из секретов репозитория и в git не хранится.

Таблицы MySQL создаются сами при первом запросе. Адрес `api.php` прописывается в приложении:
`app/src/main/res/values/account.xml` → `acct_url`.

## Google Apps Script (временный бесплатный сервер)

`google/Code.gs` — тот же протокол, что у `api.php`, данные в таблице Google «ARGEDA TV — база».
Разворачивается вручную: script.google.com → вставить код → Развернуть → Веб-приложение («от имени: я», «доступ: все»).
Адрес `…/exec` прописывается в `acct_url` (ARGEDA TV 2) и `api_url` (ARGEDA Админ). Переезд на Beget — смена адреса.
