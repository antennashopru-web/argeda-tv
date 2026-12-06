#!/bin/bash
# Защита VPS ARGEDA (от root, повторный запуск безопасен). Запускают install.sh и один раз — прежний таймер обновлений.
#  1) обновление кода из GitHub идёт от пользователя argeda, root только перезапускает службу;
#  2) fail2ban: после 6 неверных паролей SSH за 10 минут адрес блокируется на час.
set -uo pipefail
chown -R argeda:argeda /opt/argeda-tv /var/lib/argeda
cat > /usr/local/sbin/argeda-update <<'SCRIPT'
#!/bin/bash
# ARGEDA: обновить код сервера из main. Код репозитория выполняется от argeda; при коде 10 — перезапуск службы.
rc=0
runuser -u argeda -- /bin/bash /opt/argeda-tv/server/node/update.sh || rc=$?
if [ "$rc" = 10 ]; then systemctl restart argeda-api && echo "Служба перезапущена"; rc=$?; fi
exit $rc
SCRIPT
chown root:root /usr/local/sbin/argeda-update
chmod 755 /usr/local/sbin/argeda-update
cat > /etc/systemd/system/argeda-update.service <<'UNIT'
[Unit]
Description=ARGEDA: обновить код сервера из main
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/argeda-update
UNIT
systemctl daemon-reload
if ! command -v fail2ban-client >/dev/null; then
  DEBIAN_FRONTEND=noninteractive apt-get install -y -q fail2ban python3-systemd >/dev/null 2>&1 || echo "fail2ban не установился"
fi
if [ -d /etc/fail2ban ]; then
  cat > /etc/fail2ban/jail.d/argeda.local <<'JAIL'
[sshd]
enabled = true
backend = systemd
maxretry = 6
findtime = 10m
bantime = 1h
JAIL
  systemctl enable fail2ban >/dev/null 2>&1; systemctl restart fail2ban || echo "fail2ban не запустился"
fi
echo "Защита сервера настроена"
exit 0
