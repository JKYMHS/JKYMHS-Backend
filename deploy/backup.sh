#!/usr/bin/env bash
# 컨테이너 MySQL을 덤프해 /opt/jkymhs/backup에 남기고 7일 지난 것은 지운다.
# cron 예: 30 3 * * * /opt/jkymhs/backup.sh >> /opt/jkymhs/backup/backup.log 2>&1
set -euo pipefail
umask 077   # 덤프는 root만 읽게
cd "$(dirname "$0")"
mkdir -p backup
file="backup/jkymhs-$(date +%Y%m%d-%H%M).sql.gz"
trap 'rm -f -- "$file.tmp"' EXIT   # 중간에 실패하면 덜 쓴 임시 파일을 남기지 않는다
docker compose -f compose.prod.yaml \
  --env-file "${APP_ENV_FILE:-/etc/jkymhs/docker.env}" \
  --env-file "${MYSQL_ENV_FILE:-/etc/jkymhs/mysql.env}" \
  exec -T mysql sh -c \
  'mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" --single-transaction --routines --triggers --events "$MYSQL_DATABASE"' \
  | gzip > "$file.tmp"
gunzip -t "$file.tmp"
mv "$file.tmp" "$file"   # 끝까지 성공한 덤프만 남긴다
find backup -name 'jkymhs-*.sql.gz' -mtime +7 -delete
echo "백업: $file ($(du -h "$file" | cut -f1))"
