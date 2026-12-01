# Сервер аккаунтов ARGEDA TV

`www/` выкладывается на PHP-хостинг (Beget) workflow `.github/workflows/server.yml`.

- `www/api.php` — API для приставок (`?a=hello`) и панели диспетчера (вход по паролю).
- `www/panel/` — панель диспетчера (открывается с телефона).
- `config.php` создаётся при выкладке из секретов репозитория и в git не хранится.

Таблицы MySQL создаются сами при первом запросе. Адрес `api.php` прописывается в приложении:
`app/src/main/res/values/account.xml` → `acct_url`.
