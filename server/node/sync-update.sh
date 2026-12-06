#!/bin/bash
# Копия ветки update2 (APK ARGEDA TV 2 и Админа, latest.json, latest-admin.json, server.json) в /var/lib/argeda/update:
# сервер отдаёт её по адресу https://<сервер>/update/…. Сначала APK, потом json — приставка не увидит версию без файла.
set -euo pipefail
OUT=/var/lib/argeda/update
TMP=/var/lib/argeda/update-src
REPO=https://github.com/antennashopru-web/argeda-tv.git
CDN=https://cdn.jsdelivr.net/gh/antennashopru-web/argeda-tv@update2
mkdir -p "$OUT" "$TMP"
if [ ! -d "$TMP/.git" ]; then git init -q "$TMP"; fi
if timeout 120 git -C "$TMP" fetch -q --depth 1 "$REPO" update2 2>/dev/null; then
  git -C "$TMP" reset -q --hard FETCH_HEAD
  SRC="$TMP"
else
  # GitHub не открылся — берём те же файлы через jsDelivr.
  SRC="$TMP/cdn"; mkdir -p "$SRC"
  for j in latest.json latest-admin.json server.json; do curl -fsS -m 60 "$CDN/$j" -o "$SRC/$j"; done
  for j in latest.json latest-admin.json; do
    C=$(sed -nE 's/.*"code": *([0-9]+).*/\1/p' "$SRC/$j" | head -1)
    N=$([ "$j" = latest.json ] && echo "argeda-tv2-$C.apk" || echo "argeda-admin-$C.apk")
    [ -s "$SRC/$N" ] || curl -fsS -m 300 "$CDN/$N" -o "$SRC/$N"
  done
fi
for f in "$SRC"/*.apk; do
  n=$(basename "$f")
  if ! cmp -s "$f" "$OUT/$n"; then cp "$f" "$OUT/$n.tmp" && mv "$OUT/$n.tmp" "$OUT/$n"; fi
done
for f in "$SRC"/*.json; do cp "$f" "$OUT/$(basename "$f").tmp" && mv "$OUT/$(basename "$f").tmp" "$OUT/$(basename "$f")"; done
# Старые APK: держим только те, что названы в json, и постоянное имя argeda-tv2.apk.
KEEP=$(cat "$OUT"/latest*.json | sed -nE 's/.*"code": *([0-9]+).*/\1/p' | tr '\n' ' ')
for f in "$OUT"/argeda-*-[0-9]*.apk; do
  [ -e "$f" ] || continue
  c=$(basename "$f" .apk | sed -E 's/.*-([0-9]+)$/\1/')
  case " $KEEP " in *" $c "*) ;; *) rm -f "$f";; esac
done
chmod -R a+rX "$OUT"
