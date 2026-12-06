#!/bin/bash
# Таймер argeda-update (каждые 5 минут): если в main изменился код сервера — обновить его. Данные не трогаются.
# Этот файл выполняется от пользователя argeda (не root): чужой код из репозитория не получит права root.
# Перезапуск службы делает /usr/local/sbin/argeda-update (ставит harden.sh, в репозитории сам не меняется), когда этот файл выходит с кодом 10.
set -euo pipefail
if [ "$(id -u)" = 0 ]; then
  # Старый таймер запускал этот файл от root: один раз переходим на новую схему и дальше работаем от argeda.
  bash /opt/argeda-tv/server/node/harden.sh
  exec /usr/local/sbin/argeda-update
fi
# Обновления приложений раздаёт сам сервер (/update/): копия ветки update2, чтобы приставкам не нужен был GitHub.
bash /opt/argeda-tv/server/node/sync-update.sh || echo "Копия обновлений не обновилась, попробую через 5 минут"
cd /opt/argeda-tv
git fetch -q --depth 1 origin main
[ "$(git rev-parse HEAD)" = "$(git rev-parse FETCH_HEAD)" ] && exit 0
if git diff --quiet HEAD FETCH_HEAD -- server/; then git reset -q --hard FETCH_HEAD; exit 0; fi
OLD="$(git rev-parse HEAD)"
git reset -q --hard FETCH_HEAD
# Новый код не загружается — возвращаем прежний, сервер продолжает работать.
if ! node server/node/server.mjs --check; then git reset -q --hard "$OLD"; echo "Новый код сервера с ошибкой, оставлен прежний"; exit 1; fi
echo "Сервер обновлён до $(git rev-parse --short HEAD)"
exit 10
