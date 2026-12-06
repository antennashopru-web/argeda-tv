#!/bin/bash
# Установка сервера аккаунтов ARGEDA TV 2 на чистый VPS (Ubuntu 24.04+), от root:
#   curl -fsSL https://raw.githubusercontent.com/antennashopru-web/argeda-tv/main/server/node/install.sh | bash
# Ставит Node.js, Caddy (HTTPS от Let's Encrypt на <ip>.sslip.io и обычный http для старых приставок),
# службу argeda-api и таймер argeda-update: каждые 5 минут код сервера сам обновляется из main.
# Повторный запуск безопасен: база /var/lib/argeda/db.json не трогается.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
IP="$(curl -fsS4 https://api.ipify.org || hostname -I | awk '{print $1}')"
HOST="${HOST:-$(echo "$IP" | tr . -).sslip.io}"
REPO=https://github.com/antennashopru-web/argeda-tv.git
apt-get update -q
apt-get install -y -q git curl ca-certificates nodejs caddy ufw >/dev/null
node -e 'if (+process.versions.node.split(".")[0] < 18) { console.error("нужен Node 18+"); process.exit(1) }'
id argeda >/dev/null 2>&1 || useradd --system --home /var/lib/argeda --shell /usr/sbin/nologin argeda
install -d -o argeda -g argeda -m 700 /var/lib/argeda
if [ -d /opt/argeda-tv/.git ]; then git -C /opt/argeda-tv fetch -q --depth 1 origin main && git -C /opt/argeda-tv reset -q --hard origin/main
else git clone -q --depth 1 --branch main "$REPO" /opt/argeda-tv; fi
node /opt/argeda-tv/server/node/server.mjs --check

cat > /etc/systemd/system/argeda-api.service <<UNIT
[Unit]
Description=ARGEDA TV 2 сервер аккаунтов
After=network.target
[Service]
User=argeda
Environment=DATA_DIR=/var/lib/argeda PORT=8080
ExecStart=/usr/bin/node /opt/argeda-tv/server/node/server.mjs
Restart=always
RestartSec=2
[Install]
WantedBy=multi-user.target
UNIT
cat > /etc/systemd/system/argeda-update.service <<UNIT
[Unit]
Description=ARGEDA: обновить код сервера из main
[Service]
Type=oneshot
ExecStart=/bin/bash /opt/argeda-tv/server/node/update.sh
UNIT
cat > /etc/systemd/system/argeda-update.timer <<UNIT
[Unit]
Description=ARGEDA: проверка обновлений сервера каждые 5 минут
[Timer]
OnBootSec=2min
OnUnitActiveSec=5min
[Install]
WantedBy=timers.target
UNIT

cat > /etc/caddy/Caddyfile <<CADDY
$HOST {
	reverse_proxy 127.0.0.1:8080
}
http://$HOST, http://$IP {
	reverse_proxy 127.0.0.1:8080
}
CADDY

ufw allow 22/tcp >/dev/null; ufw allow 80/tcp >/dev/null; ufw allow 443/tcp >/dev/null; ufw --force enable >/dev/null
systemctl daemon-reload
systemctl enable --now argeda-api argeda-update.timer >/dev/null
systemctl restart argeda-api caddy
sleep 3
curl -fsS http://127.0.0.1:8080/ && echo
echo "Готово. Адрес сервера: https://$HOST/api  (http://$HOST/api)"
