#!/bin/bash
# Таймер argeda-update: если в main изменился код сервера — обновить и перезапустить службу. Данные не трогаются.
set -euo pipefail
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
systemctl restart argeda-api
echo "Сервер обновлён до $(git rev-parse --short HEAD)"
