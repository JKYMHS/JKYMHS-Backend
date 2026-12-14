#!/usr/bin/env bash
# 도커 이전을 되돌린다: 컨테이너를 내리고 호스트 MySQL·Redis·앱(systemd)을 다시 켠다.
# 사용법: cd /opt/jkymhs && sudo ./rollback.sh               호스트 DB는 옮기기 직전 그대로 쓴다
#         sudo ./rollback.sh --with-data   컨테이너 DB를 덤프해 호스트 DB에 덮어쓴 뒤 켠다 (옮긴 뒤 쌓인 데이터까지 가져감)
# 새 이미지만 문제라면 이 스크립트 대신 sudo ./deploy.sh <이전 커밋>
# tmux 안에서 돌린다 (SSH가 끊겨도 안전하게).
set -euo pipefail
cd "$(dirname "$0")"

APP_ENV="${APP_ENV_FILE:-/etc/jkymhs/docker.env}"
MYSQL_ENV="${MYSQL_ENV_FILE:-/etc/jkymhs/mysql.env}"
CRON_FILE="${CRON_FILE:-/etc/cron.d/jkymhs-backup}"
MARKER=migrated.ok

with_data=0
[ "${1:-}" = "--with-data" ] && with_data=1
say() { printf '\n== %s\n' "$*"; }
die() { printf '\n[중단] %s\n' "$*" >&2; exit 1; }
# env 파일에서 KEY 값을 읽는다 (preflight.sh와 같은 규칙: 마지막 줄, 따옴표 벗김, 따옴표 없는 값은 " #" 뒤 주석 버림). 없으면 빈 값
env_get() {
  local v
  v=$(grep -E "^[[:space:]]*(export[[:space:]]+)?$2[[:space:]]*=" "$1" 2>/dev/null | tail -1 | sed -E 's/^[^=]*=[[:space:]]*//') || true
  v="${v%$'\r'}"
  case "$v" in
    \"*) v="${v#\"}"; v="${v%%\"*}" ;;
    \'*) v="${v#\'}"; v="${v%%\'*}" ;;
    *) v="${v%%[[:space:]]#*}"; v="${v%"${v##*[![:space:]]}"}" ;;
  esac
  printf '%s' "$v"
}
dc() { docker compose -f compose.prod.yaml --env-file "$APP_ENV" --env-file "$MYSQL_ENV" --env-file tag.env "$@"; }
unit_exists() { systemctl list-unit-files "$1.service" --no-legend 2>/dev/null | grep -q .; }
first_unit() { local u; for u in "$@"; do if unit_exists "$u"; then echo "$u"; return; fi; done; }

[ "$(id -u)" -eq 0 ] || die "sudo ./rollback.sh 로 돌린다"
exec 9>.migrate.lock
flock -n 9 || die "migrate.sh나 rollback.sh가 이미 돌고 있다"
install -d -m 700 backup
log="backup/rollback-$(date +%Y%m%d-%H%M%S).log"
trap '' HUP
exec > >(tee -a "$log") 2>&1
tee_pid=$!
flush_log() { exec >&- 2>&-; wait "$tee_pid" 2>/dev/null || true; }
trap flush_log EXIT
echo "기록: $(pwd)/$log"

DB=$(env_get "$APP_ENV" DB_NAME); DB="${DB:-jkymhs}"
host_units=()
u=$(first_unit mysql mysqld); if [ -n "$u" ]; then host_units+=("$u"); else echo "[확인 필요] 호스트 MySQL의 systemd 이름을 못 찾았다"; fi
u=$(first_unit redis-server redis); if [ -n "$u" ]; then host_units+=("$u"); else echo "[확인 필요] 호스트 Redis의 systemd 이름을 못 찾았다"; fi

if [ "$with_data" -eq 1 ]; then
  [ -f "$MARKER" ] || die "이전이 끝난 표시($MARKER)가 없다. 컨테이너 DB가 최신이 아닐 수 있어 --with-data를 하지 않는다"
  [ "$(systemctl is-active jkymhs 2>/dev/null)" = active ] && die "호스트 앱이 이미 돌고 있다. 호스트 DB가 최신일 수 있어 덮어쓰지 않는다"
  [ -n "$(dc ps -q mysql 2>/dev/null)" ] || die "컨테이너 MySQL이 떠 있지 않다"
  echo "컨테이너 DB '$DB'로 호스트 DB '$DB'를 덮어쓴 뒤 호스트로 돌아간다. 서비스가 몇 분 멈춘다."
else
  echo "호스트로 돌아간다. 옮긴 뒤 컨테이너 DB에 쌓인 데이터는 호스트 DB에 없다 (가져가려면 --with-data)."
fi
if [ "${ROLLBACK_YES:-}" != 1 ]; then
  read -r -p "계속하려면 yes: " answer
  [ "$answer" = yes ] || die "취소했다"
fi

if [ "$with_data" -eq 1 ]; then
  say "컨테이너 DB 덤프"
  # 여기서 컨테이너를 다 내리기 전까지 실패하면 컨테이너를 다시 켜서 서비스를 살린다
  trap 'code=$?; trap - EXIT; if [ $code -ne 0 ]; then echo "[실패] 컨테이너를 다시 켠다"; dc up -d; fi; flush_log; exit $code' EXIT
  dc stop app
  dump="backup/container-$(date +%Y%m%d-%H%M%S).sql.gz"
  ( umask 077
    dc exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -uroot --single-transaction --routines --triggers --events --set-gtid-purged=OFF "$MYSQL_DATABASE"' \
      | gzip > "$dump.tmp" )
  gunzip -t "$dump.tmp"
  mv "$dump.tmp" "$dump"
  echo "덤프: $dump ($(du -h "$dump" | cut -f1))"
fi

say "컨테이너 내리기"
if [ "$with_data" -eq 0 ]; then
  trap 'code=$?; trap - EXIT; if [ $code -ne 0 ]; then echo "[실패] 컨테이너를 다시 켠다"; dc up -d; fi; flush_log; exit $code' EXIT
fi
dc stop
# 여기부터 실패하면 양쪽이 다 꺼져 있을 수 있다. 호스트 서비스를 끄고 도커로 다시 돌아가는 명령을 남긴다
back="sudo systemctl disable --now jkymhs ${host_units[*]} ; cd $(pwd) && sudo docker compose -f compose.prod.yaml --env-file $APP_ENV --env-file $MYSQL_ENV --env-file tag.env up -d"
trap 'code=$?; trap - EXIT; if [ $code -ne 0 ]; then echo "[실패] 지금 호스트 앱도 컨테이너도 꺼져 있을 수 있다. 원인을 못 고치면 도커로 다시 돌아간다: $back"; fi; flush_log; exit $code' EXIT

say "호스트 MySQL·Redis 켜기"
if ((${#host_units[@]})); then systemctl enable --now "${host_units[@]}"; fi
for _ in $(seq 1 30); do mysqladmin ping --silent >/dev/null 2>&1 && break; sleep 2; done
mysqladmin ping --silent >/dev/null 2>&1 || die "호스트 MySQL이 안 뜬다: systemctl status mysql. 도커로 돌아가려면 sudo docker compose ... up -d (docs 참고)"

if [ "$with_data" -eq 1 ]; then
  say "호스트 DB에 복원"
  before="backup/host-before-rollback-$(date +%Y%m%d-%H%M%S).sql.gz"
  ( umask 077; mysqldump --single-transaction --routines --triggers --events --set-gtid-purged=OFF "$DB" | gzip > "$before" ) \
    || die "덮어쓰기 전 호스트 DB 덤프가 실패했다. 호스트 DB는 아직 안 바뀌었다"
  echo "덮어쓰기 전 호스트 DB도 남겼다: $before"
  if ! gunzip -c "$dump" | mysql "$DB"; then
    die "복원이 중간에 실패했다. 호스트 DB가 반쯤 바뀌었을 수 있다. 원래대로: gunzip -c $before | sudo mysql $DB"
  fi
  echo "복원 끝"
fi

say "호스트 앱 켜기"
systemctl enable --now jkymhs
for _ in $(seq 1 40); do
  code=$(curl -s -o /dev/null -w '%{http_code}' --connect-timeout 2 --max-time 5 'http://localhost:8080/api/contents?page=0&size=1' || true)
  if [ "$code" != 000 ] && [ "${code:0:1}" != 5 ]; then
    rm -f "$MARKER" "$CRON_FILE"   # 컨테이너 백업 cron은 호스트로 돌아온 게 확인된 뒤에 지운다
    echo "앱 응답 확인: HTTP $code. 호스트로 돌아왔다. 다시 옮길 때는 sudo ./migrate.sh --fresh"
    exit 0
  fi
  sleep 3
done
die "호스트 앱이 2분 안에 응답하지 않는다: journalctl -u jkymhs -n 80"
