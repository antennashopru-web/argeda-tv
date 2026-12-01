# Сервер аккаунтов ARGEDA TV

`www/` выкладывается на PHP-хостинг (Beget) workflow `.github/workflows/server.yml`.

- `www/api.php` — API для ARGEDA TV 2 (вход/регистрация клиента, `?a=hello` раз в минуту) и для панели диспетчера (вход по паролю).
- `www/panel/` — панель диспетчера: открывается в приложении «ARGEDA Админ» (модуль `admin/`, адрес в `admin/src/main/res/values/strings.xml` → `panel_url`) и в браузере.
- `config.php` создаётся при выкладке из секретов репозитория и в git не хранится.

Таблицы MySQL создаются сами при первом запросе. Адрес `api.php` прописывается в приложении:
`app/src/main/res/values/account.xml` → `acct_url`.
