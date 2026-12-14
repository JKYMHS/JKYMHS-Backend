#!/usr/bin/env bash
# 도커로 옮기기 전 서버 점검 (docs/deploy/docker-migration.md 0단계). 읽기만 하고 아무것도 바꾸지 않는다.
# 사용법: cd /opt/jkymhs && sudo ./preflight.sh
# 비밀값은 출력하지 않는다. 키 이름만 보여 준다.
set -uo pipefail
cd "$(dirname "$0")"

APP_ENV="${APP_ENV_FILE:-/etc/jkymhs/docker.env}"
MYSQL_ENV="${MYSQL_ENV_FILE:-/etc/jkymhs/mysql.env}"
IMAGE=ghcr.io/jkymhs/jkymhs-backend
fails=0 warns=0

ok()   { printf '  [OK]   %s\n' "$*"; }
warn() { printf '  [WARN] %s\n' "$*"; warns=$((warns + 1)); }
fail() { printf '  [FAIL] %s\n' "$*"; fails=$((fails + 1)); }
section() { printf '\n== %s\n' "$*"; }

# env 파일에서 KEY의 값을 읽는다 (마지막 줄이 이김). compose처럼 따옴표를 벗기고,
# 따옴표 없는 값은 공백 뒤 #부터 주석으로 버린다. 화면에는 안 찍는다.
env_raw() {
  local v
  v=$(grep -E "^[[:space:]]*(export[[:space:]]+)?$2[[:space:]]*=" "$1" 2>/dev/null | tail -1 | sed -E 's/^[^=]*=[[:space:]]*//')
  printf '%s' "${v%$'\r'}"
}
env_get() {
  local v; v=$(env_raw "$1" "$2")
  case "$v" in
    \"*) v="${v#\"}"; v="${v%%\"*}" ;;
    \'*) v="${v#\'}"; v="${v%%\'*}" ;;
    *) v="${v%%[[:space:]]#*}"; v="${v%"${v##*[![:space:]]}"}" ;;  # 주석을 떼고 끝 공백도 뗀다 (compose와 같게)
  esac
  printf '%s' "$v"
}
# 홑 $가 있는 키 이름을 찍는다. 작은따옴표 값은 compose가 치환하지 않으니 건너뛴다.
dollar_keys() {
  local k v
  while read -r k; do
    [[ "$(env_raw "$1" "$k")" == \'* ]] && continue
    v=$(env_get "$1" "$k"); v="${v//\$\$/}"
    [[ "$v" == *'$'* ]] && printf '%s ' "$k"
  done < <(env_keys "$1")
}
env_keys() { grep -oE '^[[:space:]]*(export[[:space:]]+)?[A-Za-z_][A-Za-z0-9_]*[[:space:]]*=' "$1" | sed -E 's/^[[:space:]]*(export[[:space:]]+)?//; s/[[:space:]]*=$//' | sort -u; }

[ "$(id -u)" -eq 0 ] || warn "root가 아니다. sudo ./preflight.sh로 돌려야 DB·도커 점검이 맞게 나온다"

section "도커"
if command -v docker >/dev/null && ! docker info >/dev/null 2>&1; then
  fail "docker 명령은 있는데 데몬에 못 붙는다: sudo systemctl status docker"
  root_dir=/
elif command -v docker >/dev/null; then
  ok "docker $(docker version --format '{{.Server.Version}}' 2>/dev/null || echo '?')"
  if docker compose version >/dev/null 2>&1; then ok "$(docker compose version --short 2>/dev/null | sed 's/^/compose /')"
  else fail "docker compose v2가 없다: sudo apt-get install -y docker-compose-v2"; fi
  if docker run --rm hello-world >/dev/null 2>&1; then ok "hello-world 컨테이너가 떴다 (nesting 됨)"
  else fail "hello-world가 안 뜬다. Docker Hub에서 이미지를 못 받았거나, LXC nesting(필요하면 keyctl)이 꺼져 있다. 후자면 Xquare에 요청한다"; fi
  driver=$(docker info --format '{{.Driver}}' 2>/dev/null)
  case "$driver" in
    overlay2|overlayfs) ok "저장 방식 $driver" ;;
    "") warn "저장 방식을 못 읽었다" ;;
    *) warn "저장 방식이 $driver다. vfs면 이미지가 디스크를 몇 배로 먹는다" ;;
  esac
  root_dir=$(docker info --format '{{.DockerRootDir}}' 2>/dev/null || echo /var/lib/docker)
else
  fail "docker가 없다: sudo apt-get install -y docker.io docker-compose-v2"
  root_dir=/
fi

section "디스크·메모리"
probe="$root_dir"; while [ ! -e "$probe" ]; do probe=$(dirname "$probe"); done
free_gb=$(df -BG --output=avail "$probe" | tail -1 | tr -dc 0-9)
db_mb=$(du -sm /var/lib/mysql 2>/dev/null | cut -f1)
need_gb=$(( 2 + ${db_mb:-0} * 2 / 1024 + 1 ))
if [ "${free_gb:-0}" -ge "$need_gb" ]; then ok "$probe 여유 ${free_gb}GB (필요 약 ${need_gb}GB: 이미지 + DB 복사본·덤프)"
else fail "$probe 여유 ${free_gb}GB, 필요 약 ${need_gb}GB"; fi
[ -n "${db_mb:-}" ] && ok "호스트 MySQL 데이터 ${db_mb}MB"
avail_mb=$(awk '/MemAvailable/ {print int($2/1024)}' /proc/meminfo)
total_mb=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo)
if [ "$total_mb" -ge 3500 ]; then ok "메모리 전체 ${total_mb}MB, 지금 남은 ${avail_mb}MB (컨테이너 제한 합 약 2.9GB)"
else warn "메모리 전체 ${total_mb}MB. 컨테이너 제한 합 약 2.9GB에 비해 빠듯하다"; fi

section "8080 포트·방화벽"
if command -v ufw >/dev/null && LC_ALL=C ufw status 2>/dev/null | grep -q '^Status: active'; then
  if LC_ALL=C ufw status | grep -qE '(^|[^0-9])8080([^0-9]|$)'; then
    warn "ufw에 8080 규칙이 있다. 도커가 연 포트는 ufw를 거치지 않으니 DOCKER-USER 체인에 같은 규칙을 넣는다"
  elif LC_ALL=C ufw status verbose | grep -qE '^Default: (deny|reject) \(incoming\)'; then
    warn "ufw가 들어오는 연결을 기본으로 막고 있다. 도커가 연 8080은 이 막음을 거치지 않아 누구에게나 열린다. 필요하면 DOCKER-USER 체인으로 막는다"
  else ok "ufw는 켜져 있고 기본으로 들어오는 연결을 허용한다"; fi
else ok "ufw가 꺼져 있거나 없다 (막아 둔 규칙 없음)"; fi
if command -v ss >/dev/null; then
  holder=$(ss -ltnp 2>/dev/null | awk '$4 ~ /:8080$/ {print $NF}' | head -1)
  [ -n "$holder" ] && ok "지금 8080을 쓰는 프로세스: $holder (옮길 때 systemctl stop jkymhs로 비운다)"
fi

section "/opt/jkymhs 파일"
for f in compose.prod.yaml deploy.sh backup.sh; do
  if [ -f "$f" ]; then ok "$f 있음"; else fail "$f 없음 (저장소 deploy/에서 복사)"; fi
done
for f in deploy.sh backup.sh; do [ -f "$f" ] && [ ! -x "$f" ] && fail "$f에 실행 권한이 없다: sudo chmod +x $f"; done
if [ -d backup ]; then
  mode=$(stat -c %a backup); [ "$mode" = 700 ] && ok "backup/ 권한 700" || warn "backup/ 권한이 $mode다. 700으로: sudo chmod 700 backup"
else fail "backup/ 없음: sudo install -d -m 700 /opt/jkymhs/backup"; fi
if [ -f tag.env ]; then
  TAG=$(env_get tag.env TAG); [ -n "$TAG" ] && ok "tag.env TAG=$TAG" || { fail "tag.env에 TAG가 없다"; TAG=develop; }
else fail "tag.env 없음: echo 'TAG=develop' | sudo tee tag.env"; TAG=develop; fi

section "env 파일"
check_mode() { local m; m=$(stat -c %a "$1"); [ "$m" = 600 ] && ok "$1 권한 600" || warn "$1 권한이 $m다: sudo chmod 600 $1"; }
if [ -f "$MYSQL_ENV" ]; then
  check_mode "$MYSQL_ENV"
  [ -n "$(env_get "$MYSQL_ENV" MYSQL_ROOT_PASSWORD)" ] && ok "MYSQL_ROOT_PASSWORD 있음" || fail "$MYSQL_ENV에 MYSQL_ROOT_PASSWORD가 없다"
  bad=$(dollar_keys "$MYSQL_ENV"); [ -n "$bad" ] && fail "mysql.env 값에 \$가 하나만 있다 (\$\$로 바꿔야 함): $bad"
else fail "$MYSQL_ENV 없음"; fi

if [ -f "$APP_ENV" ]; then
  check_mode "$APP_ENV"
  [ "$(readlink -f "$APP_ENV")" = /etc/jkymhs/jkymhs.env ] && fail "docker.env가 원본 jkymhs.env를 가리킨다. 복사본을 써야 한다"
  [ -f /etc/jkymhs/jkymhs.env ] && ok "원본 jkymhs.env는 그대로 있다 (되돌리기용)"
  [ "$(env_get "$APP_ENV" DB_USERNAME)" = root ] && fail "DB_USERNAME이 root다. 컨테이너 MySQL은 root를 앱 계정으로 만들 수 없다. 다른 이름(예: jkymhs)으로 바꾼다"
  for k in JWT_SECRET DB_PASSWORD; do
    [ -n "$(env_get "$APP_ENV" "$k")" ] && ok "$k 있음" || fail "$k가 비었다"
  done
  grep -qE '^[[:space:]]*(export[[:space:]]+)?MYSQL_ROOT_PASSWORD=' "$APP_ENV" \
    && warn "docker.env에도 MYSQL_ROOT_PASSWORD가 있다. 앱에 넘어가니 mysql.env에만 둔다"
  localish=() spring=()
  while read -r k; do
    v=$(env_get "$APP_ENV" "$k")
    case "$k" in
      # 연결 대상·계정을 바꾸는 값만. HIKARI_* 같은 성능 설정은 상관없다
      SPRING_DATASOURCE_URL|SPRING_DATASOURCE_USERNAME|SPRING_DATASOURCE_PASSWORD|SPRING_DATA_REDIS_URL|SPRING_DATA_REDIS_HOST|SPRING_DATA_REDIS_PORT|SPRING_DATA_REDIS_USERNAME|SPRING_DATA_REDIS_PASSWORD|SPRING_DATA_REDIS_SSL_ENABLED) spring+=("$k") ;;
      DB_HOST|DB_PORT|REDIS_HOST|REDIS_PORT|FRONTEND_BASE_URL|CORS_ALLOWED_ORIGINS) ;;  # compose가 덮거나 브라우저 주소라 상관없음
      *) [[ "$v" == *localhost* || "$v" == *127.0.0.1* ]] && localish+=("$k") ;;
    esac
  done < <(env_keys "$APP_ENV")
  bad=$(dollar_keys "$APP_ENV")
  [ -n "$bad" ] && fail "값에 \$가 하나만 있다 (\$\$로 바꿔야 함, 작은따옴표 값은 그대로 둔다): $bad" || ok "값에 홑 \$ 없음"
  ((${#spring[@]})) && fail "compose의 DB_HOST=mysql 등보다 우선하는 값이 있다. 지운다: ${spring[*]}" || ok "DB·Redis 연결을 덮어쓰는 SPRING_* 값 없음"
  ((${#localish[@]})) && warn "컨테이너 안에서 닿지 않는 localhost 값: ${localish[*]}"
  if [ -z "$(env_get "$APP_ENV" MAIL_HOST)" ]; then warn "MAIL_HOST가 없어 기본값 localhost:1025를 쓴다. 메일을 보낸다면 실제 SMTP 주소를 넣는다"; fi
  csv=$(env_get "$APP_ENV" TOUR_IMPORT_CSV_DIR); [ "$csv" != / ] && csv="${csv%/}"
  if [ -n "$csv" ]; then
    # compose가 해석한 app 서비스의 볼륨 중 컨테이너 쪽 경로가 이 폴더(또는 그 위)인 게 있는지 본다
    vargs=(-f compose.prod.yaml --env-file "$APP_ENV"); [ -f "$MYSQL_ENV" ] && vargs+=(--env-file "$MYSQL_ENV"); [ -f tag.env ] && vargs+=(--env-file tag.env)
    if command -v python3 >/dev/null && docker compose "${vargs[@]}" config --format json 2>/dev/null \
        | CSV="$csv" python3 -c 'import json,os,sys
c=os.environ["CSV"]; vs=json.load(sys.stdin)["services"]["app"].get("volumes") or []
sys.exit(0 if any(v.get("target") and (c==v["target"].rstrip("/") or c.startswith(v["target"].rstrip("/")+"/")) for v in vs) else 1)' 2>/dev/null; then
      ok "TOUR_IMPORT_CSV_DIR 폴더가 app 컨테이너에 붙어 있다"
    else warn "TOUR_IMPORT_CSV_DIR=$csv. compose의 app에 volumes: - $csv:$csv:ro 를 넣어야 한다"; fi
  fi
else fail "$APP_ENV 없음: sudo install -m 600 /etc/jkymhs/jkymhs.env $APP_ENV 후 고친다"; fi

section "compose 설정"
if command -v docker >/dev/null && [ -f compose.prod.yaml ] && [ -f "$APP_ENV" ] && [ -f "$MYSQL_ENV" ]; then
  args=(-f compose.prod.yaml --env-file "$APP_ENV" --env-file "$MYSQL_ENV"); [ -f tag.env ] && args+=(--env-file tag.env)
  # 오류 메시지에 비밀값이 그대로 들어갈 수 있어서 내용은 찍지 않는다
  if docker compose "${args[@]}" config -q >/dev/null 2>&1; then ok "compose 설정을 읽었다"
  else fail "compose 설정을 못 읽는다. 비밀값이 보일 수 있으니 혼자 있을 때 sudo docker compose ${args[*]} config -q 로 본다"; fi
fi

section "GHCR 이미지"
if command -v docker >/dev/null; then
  if docker manifest inspect "$IMAGE:$TAG" >/dev/null 2>&1; then ok "$IMAGE:$TAG 를 받을 수 있다"
  else fail "$IMAGE:$TAG 를 못 받는다. 패키지를 공개로 바꾸거나 sudo docker login ghcr.io (read:packages 토큰)"; fi
fi

section "호스트 MySQL"
DB=$(env_get "$APP_ENV" DB_NAME); DB="${DB:-jkymhs}"
if command -v mysql >/dev/null; then
  if counts=$(mysql -N -e "select (select count(*) from information_schema.triggers where trigger_schema='$DB'), (select count(*) from information_schema.routines where routine_schema='$DB'), (select count(*) from information_schema.events where event_schema='$DB')" 2>/dev/null); then
    read -r t r e <<<"$counts"
    [ "$t$r$e" = 000 ] && ok "트리거·루틴·이벤트 없음" || warn "트리거 $t, 루틴 $r, 이벤트 $e개. DEFINER가 jkymhs@localhost라 옮긴 뒤 실패할 수 있다"
    tables=$(mysql -N -e "select count(*) from information_schema.tables where table_schema='$DB'" 2>/dev/null)
    [ "${tables:-0}" -gt 0 ] && ok "$DB 테이블 ${tables}개" || fail "$DB 스키마에 테이블이 없다. docker.env의 DB_NAME이 호스트 DB 이름과 같은지 본다"
  else warn "호스트 MySQL에 못 들어갔다 (sudo로 돌렸는지, DB 이름이 $DB인지)"; fi
else warn "mysql 명령이 없다. 호스트 MySQL 점검은 건너뛴다"; fi
if command -v systemctl >/dev/null; then
  st=$(systemctl is-active jkymhs 2>/dev/null)
  [ "$st" = active ] && ok "jkymhs 서비스가 돌고 있다" || warn "jkymhs 서비스 상태가 ${st:-unknown}다. 지금 운영 앱이 안 도는지 본다"
fi

printf '\n결과: FAIL %d, WARN %d\n' "$fails" "$warns"
if [ "$fails" -gt 0 ]; then echo "FAIL을 먼저 고친 뒤 옮긴다."; exit 1; fi
echo "FAIL 없음. WARN을 읽어 보고 괜찮으면 1단계(옮기기)로 간다."
