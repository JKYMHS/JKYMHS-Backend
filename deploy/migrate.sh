#!/usr/bin/env bash
# 호스트 앱·MySQL·Redis를 compose로 옮긴다 (docs/deploy/docker-migration.md 1·2단계). 서비스가 몇 분 멈춘다.
# 사용법: cd /opt/jkymhs && sudo ./migrate.sh [태그]          태그를 안 주면 tag.env 값(없으면 develop)
#         sudo ./migrate.sh --fresh [태그]   지난 시도가 실패해 컨테이너 DB 볼륨이 남았을 때. 볼륨을 지우고 다시 옮긴다
# SSH가 끊겨도 멈추지 않게 tmux 안에서 돌린다: tmux new -s migrate
#
# 순서: 점검·이미지 받기 → 확인 → 호스트 앱 내림 → 컨테이너 DB 띄움 → 덤프 → 복원 → 행 수 비교
#       → 호스트 MySQL·Redis 멈춤(메모리 확보) → 앱 배포·응답 확인 → 호스트 서비스 부팅 때 안 뜨게
#       → 매일 백업 cron → 옛 인덱스 정리 → 백업 한 번
# 앱 응답 확인까지 어느 단계든 실패하면 컨테이너를 내리고 호스트 MySQL·Redis·앱을 다시 켠다. 호스트 DB는 읽기만 한다.
# 출력은 backup/migrate-날짜.log에도 남는다.
set -euo pipefail
cd "$(dirname "$0")"
here=$(pwd)

APP_ENV="${APP_ENV_FILE:-/etc/jkymhs/docker.env}"
MYSQL_ENV="${MYSQL_ENV_FILE:-/etc/jkymhs/mysql.env}"
CRON_FILE="${CRON_FILE:-/etc/cron.d/jkymhs-backup}"
PROJECT="${COMPOSE_PROJECT_NAME:-jkymhs}"
MARKER=migrated.ok   # 이전이 끝났다는 표시. 있으면 다시 옮기지 않는다

fresh=0
if [ "${1:-}" = "--fresh" ]; then fresh=1; shift; fi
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
# 컨테이너 MySQL에 root로 SQL을 보낸다 (비밀번호는 컨테이너 안의 환경변수로만 쓴다)
cdb() { dc exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -N "$@"' mysql "$@"; }
unit_exists() { systemctl list-unit-files "$1.service" --no-legend 2>/dev/null | grep -q .; }
first_unit() { local u; for u in "$@"; do if unit_exists "$u"; then echo "$u"; return; fi; done; }

[ "$(id -u)" -eq 0 ] || die "sudo ./migrate.sh 로 돌린다"
[ -f tag.env ] || die "tag.env가 없다. 먼저 sudo ./setup.sh"
# migrate·rollback이 동시에 돌지 않게 한다
exec 9>.migrate.lock
flock -n 9 || die "migrate.sh나 rollback.sh가 이미 돌고 있다"

# SSH가 끊겨도(SIGHUP) 끝까지 가고, 출력은 파일에도 남긴다. tee도 HUP을 무시하도록 이 순서로 건다.
install -d -m 700 backup
log="backup/migrate-$(date +%Y%m%d-%H%M%S).log"
trap '' HUP
exec > >(tee -a "$log") 2>&1
tee_pid=$!
# 끝날 때 tee가 마지막 줄까지 화면·파일에 쓰고 나가길 기다린다
flush_log() { exec >&- 2>&-; wait "$tee_pid" 2>/dev/null || true; }
trap flush_log EXIT
echo "기록: $here/$log  (tmux 안에서 돌려야 SSH가 끊겨도 안전하다)"

tag="${1:-$(env_get tag.env TAG)}"; tag="${tag:-develop}"
DB=$(env_get "$APP_ENV" DB_NAME); DB="${DB:-jkymhs}"
mysql_unit=$(first_unit mysql mysqld); redis_unit=$(first_unit redis-server redis)
[ -n "$mysql_unit" ] || echo "[확인 필요] 호스트 MySQL의 systemd 이름(mysql/mysqld)을 못 찾았다. 끄고 켜는 일은 건너뛴다"
[ -n "$redis_unit" ] || echo "[확인 필요] 호스트 Redis의 systemd 이름(redis-server/redis)을 못 찾았다. 끄고 켜는 일은 건너뛴다"
host_units=()
[ -n "$mysql_unit" ] && host_units+=("$mysql_unit")
[ -n "$redis_unit" ] && host_units+=("$redis_unit")

say "점검"
[ -f "$MARKER" ] && die "이미 옮겼다($MARKER). 컨테이너 DB에 쌓인 데이터를 지울 수 있어 다시 돌리지 않는다. 되돌리려면 sudo ./rollback.sh"
mysqladmin ping --silent >/dev/null 2>&1 || die "호스트 MySQL이 꺼져 있다. 옮길 원본이 없다: systemctl status ${mysql_unit:-mysql}"
[ "$(systemctl is-active jkymhs 2>/dev/null)" = active ] || echo "[참고] 호스트 앱 jkymhs가 지금 돌고 있지 않다"
./preflight.sh || die "preflight에 FAIL이 있다. 고친 뒤 다시 돌린다"
if docker volume inspect "${PROJECT}_mysql-data" >/dev/null 2>&1 && [ "$fresh" -eq 0 ]; then
  die "컨테이너 DB 볼륨(${PROJECT}_mysql-data)이 지난 시도에서 남아 있다. 지우고 다시 옮기려면 sudo ./migrate.sh --fresh $tag"
fi
if crontab -l 2>/dev/null | grep -q 'backup\.sh'; then
  echo "[확인 필요] root crontab에 이미 backup.sh가 있다. 이 스크립트가 $CRON_FILE 을 만들면 백업이 두 번 돈다. sudo crontab -e 로 지운다"
fi

say "이미지 받기 (서비스를 멈추기 전에)"
TAG="$tag" dc pull -q app mysql redis || die "이미지 '$tag'를 못 받았다. 태그가 맞는지, GHCR 권한이 있는지 본다"

hour=$(date +%H)
if [ "$((10#$hour))" -lt 4 ]; then echo "지금은 ${hour}시다. TourAPI 하루 호출 수가 0부터 다시 세지니 새벽 4시 동기화가 끝난 뒤가 낫다."; fi
echo
echo "호스트 DB '$DB'를 컨테이너로 옮기고 이미지 '$tag'로 앱을 띄운다. 그동안 서비스가 몇 분 멈춘다."
if [ "${MIGRATE_YES:-}" != 1 ]; then
  read -r -p "계속하려면 yes: " answer
  [ "$answer" = yes ] || die "취소했다"
fi

if [ "$fresh" -eq 1 ]; then
  say "지난 시도의 컨테이너 DB 볼륨 지우기"
  [ -f "$MARKER" ] && die "그새 이전이 끝났다($MARKER). 볼륨을 지우지 않는다"
  dc rm -sf mysql >/dev/null 2>&1 || true
  docker volume rm "${PROJECT}_mysql-data" >/dev/null 2>&1 || true
  echo "지웠다 (호스트 DB는 그대로다)"
fi

prev_tag_env=$(cat tag.env)
rollback() {
  local code=$?
  set +e                 # 되돌리기는 어느 줄이 실패해도 끝까지 간다
  trap '' INT TERM
  trap - EXIT
  [ "$code" -eq 0 ] && return
  printf '\n[실패] 되돌린다: 컨테이너를 내리고 호스트 MySQL·Redis·앱을 다시 켠다\n'
  dc stop >/dev/null 2>&1
  printf '%s\n' "$prev_tag_env" > tag.env   # 실패한 태그가 남지 않게
  ((${#host_units[@]})) && systemctl start "${host_units[@]}"
  systemctl start jkymhs
  echo "호스트 앱 상태: $(systemctl is-active jkymhs 2>/dev/null)"
  echo "호스트 DB와 원본 jkymhs.env는 바뀌지 않았다. 원인을 고친 뒤 sudo ./migrate.sh --fresh 로 다시 옮긴다. 기록: $here/$log"
  flush_log
  exit "$code"
}
trap rollback EXIT
started=$(date +%s)

say "1) 호스트 앱 내리기, 컨테이너 MySQL·Redis 띄우기"
systemctl stop jkymhs
dc up -d --wait mysql redis
existing=$(cdb -e "select count(*) from information_schema.tables where table_schema='$DB'")
[ "$existing" = 0 ] || die "컨테이너 DB '$DB'에 이미 표가 ${existing}개 있다. --fresh로 다시 돌린다"

say "2) 호스트 DB 덤프"
dump="backup/host-$(date +%Y%m%d-%H%M%S).sql.gz"
( umask 077; mysqldump --single-transaction --routines --triggers --events --set-gtid-purged=OFF "$DB" | gzip > "$dump.tmp" )
gunzip -t "$dump.tmp"
mv "$dump.tmp" "$dump"
echo "덤프: $here/$dump ($(du -h "$dump" | cut -f1))"

say "3) 컨테이너 DB로 복원"
gunzip -c "$dump" | cdb "$DB"
echo "복원 끝"

say "4) 행 수 비교"
count_sql=$(mysql -N -e "select concat('select ''', table_name, ''', count(*) from \`', table_name, '\`;') from information_schema.tables where table_schema='$DB' and table_type='BASE TABLE' order by table_name")
[ -n "$count_sql" ] || die "호스트 DB '$DB'에 표가 없다"
host_counts=$(printf '%s\n' "$count_sql" | mysql -N "$DB")
docker_counts=$(printf '%s\n' "$count_sql" | cdb "$DB")
if [ "$host_counts" != "$docker_counts" ]; then
  diff <(printf '%s\n' "$host_counts") <(printf '%s\n' "$docker_counts") || true
  die "행 수가 다르다 (왼쪽 호스트, 오른쪽 컨테이너)"
fi
echo "표 $(printf '%s\n' "$host_counts" | wc -l)개, 행 $(printf '%s\n' "$host_counts" | awk '{s+=$2} END {print s}')개 모두 같다"

say "5) 호스트 MySQL·Redis 멈추기 (앱 컨테이너가 뜰 메모리를 비운다. 실패하면 다시 켠다)"
if ((${#host_units[@]})); then systemctl stop "${host_units[@]}"; fi
echo "멈춤: ${host_units[*]:-없음}"

say "6) 앱 배포"
./deploy.sh "$tag"
date '+%F %T' > "$MARKER"
trap flush_log EXIT
set +e   # 여기부터는 서비스가 이미 돈다. 뒷정리가 실패해도 되돌리지 않고 알려만 준다
echo "서비스가 다시 돈다 (멈춘 시간 약 $(( $(date +%s) - started )) 초)"

say "7) 호스트 서비스를 부팅 때 안 뜨게 (데이터는 그대로 둔다)"
if systemctl disable jkymhs "${host_units[@]}" >/dev/null 2>&1; then echo "끔: jkymhs ${host_units[*]}"
else echo "[확인 필요] 호스트 서비스 disable이 실패했다"; fi

say "8) 매일 03:30 백업"
# 이번에 쓴 env 파일 경로와 프로젝트 이름을 cron에도 그대로 넘긴다
printf '# 컨테이너 MySQL 매일 백업, 7일 보관 (migrate.sh가 만듦)\n30 3 * * * root APP_ENV_FILE=%q MYSQL_ENV_FILE=%q COMPOSE_PROJECT_NAME=%q %q/backup.sh >> %q/backup/backup.log 2>&1\n' \
  "$APP_ENV" "$MYSQL_ENV" "$PROJECT" "$here" "$here" > "$CRON_FILE"
chmod 644 "$CRON_FILE"
echo "$CRON_FILE"
systemctl is-active --quiet cron || echo "[확인 필요] cron 서비스가 돌고 있지 않다: sudo systemctl enable --now cron"
./backup.sh || echo "[확인 필요] 첫 백업이 실패했다. sudo ./backup.sh 로 원인을 본다"

say "9) DB 정리"
has_index() { [ "$(cdb -e "select count(*) from information_schema.statistics where table_schema='$DB' and table_name='contents' and index_name='$1'")" != 0 ]; }
if has_index idx_contents_type_popularity; then
  if has_index idx_contents_type_popularity_desc; then
    cdb "$DB" -e "ALTER TABLE contents DROP INDEX idx_contents_type_popularity, ALGORITHM = INPLACE, LOCK = NONE" \
      && echo "옛 인기순 인덱스 idx_contents_type_popularity 지움"
  else echo "새 인기순 인덱스가 아직 없어 옛 인덱스를 남겨 둔다"; fi
else echo "옛 인기순 인덱스 없음"; fi
if [ -n "$(cdb "$DB" -e "SHOW COLUMNS FROM trips LIKE 'visit_email_claimed_at'")" ]; then echo "trips.visit_email_claimed_at 있음"
else echo "[확인 필요] trips.visit_email_claimed_at이 없다. JPA_DDL_AUTO를 끈 경우 docs의 ALTER를 실행한다"; fi

say "10) 메모리 제한"
docker stats --no-stream --format '{{.Name}}  {{.MemUsage}}' | grep -E "^${PROJECT}-"

cat <<EOF

끝났다. https://edgl.dsmhs.kr 에서 로그인·목록·일정 저장을 한 번씩 해 본다.
  배포:         sudo ./deploy.sh <커밋 7자리>
  되돌리기:     sudo ./rollback.sh                (호스트 DB는 옮기기 직전 그대로)
                sudo ./rollback.sh --with-data    (옮긴 뒤 쌓인 데이터까지 호스트로)
  호스트 덤프:  $here/$dump
  기록:         $here/$log
2주 동안 문제가 없으면 /var/lib/mysql, /opt/jkymhs/app.jar를 지워도 된다.
EOF
