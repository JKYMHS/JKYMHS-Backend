#!/usr/bin/env bash
# 도커로 옮기기 전 준비를 한 번에 한다 (docs/deploy/docker-migration.md 0단계). 서비스는 멈추지 않는다.
# 사용법: cd /opt/jkymhs && sudo ./setup.sh
# 여러 번 돌려도 된다. 이미 있는 파일(docker.env, mysql.env, tag.env)은 건드리지 않는다.
#
# 하는 일
#  1) docker.io·docker-compose-v2가 없으면 설치하고 hello-world로 컨테이너가 뜨는지 본다
#  2) backup/ (700), tag.env(TAG=develop)
#  3) mysql.env: 컨테이너 MySQL root 비밀번호를 새로 만든다
#  4) docker.env: 원본 jkymhs.env를 복사해 도커에 맞게 고친다 (원본은 그대로 둔다)
#     - SPRING_DATASOURCE_URL·USERNAME·PASSWORD와 SPRING_DATA_REDIS_*는 주석 처리
#       (URL의 DB 이름은 DB_NAME으로, 계정·비밀번호는 DB_USERNAME·DB_PASSWORD가 비어 있으면 옮겨 담는다)
#     - systemd만의 문법(따옴표 없는 값의 \, 큰따옴표 안의 \$ 같은 것)이 있으면 추측하지 않고 멈춘다
#     - $가 든 값은 compose가 변수로 읽지 않게 작은따옴표로 감싼다 (systemd는 $를 그대로 쓰므로 값은 같다)
#     - DB_PASSWORD가 끝내 없으면 새로 만든다 (컨테이너 MySQL의 앱 계정이 이 비밀번호로 생긴다)
#  5) 이미지를 미리 받는다 (GHCR 권한이 있을 때)
#  6) preflight.sh로 점검한다
set -euo pipefail
cd "$(dirname "$0")"

SRC_ENV="${SRC_ENV_FILE:-/etc/jkymhs/jkymhs.env}"
APP_ENV="${APP_ENV_FILE:-/etc/jkymhs/docker.env}"
MYSQL_ENV="${MYSQL_ENV_FILE:-/etc/jkymhs/mysql.env}"

say() { printf '\n== %s\n' "$*"; }
die() { printf '\n[중단] %s\n' "$*" >&2; exit 1; }
rand_hex() { head -c "$1" /dev/urandom | od -An -tx1 | tr -d ' \n'; }

[ "$(id -u)" -eq 0 ] || die "sudo ./setup.sh 로 돌린다"

say "1) 도커"
if ! command -v docker >/dev/null || ! docker compose version >/dev/null 2>&1; then
  apt-get update -q
  # needrestart가 라이브러리가 바뀐 서비스(운영 앱 포함)를 알아서 재시작하지 않게 목록만 찍게 한다
  DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l apt-get install -y -q docker.io docker-compose-v2
fi
systemctl enable --now docker >/dev/null 2>&1 || true
docker info >/dev/null 2>&1 || die "도커 데몬에 못 붙는다: systemctl status docker"
if docker run --rm hello-world >/dev/null 2>&1; then echo "컨테이너가 뜬다"
else die "hello-world가 안 뜬다. Docker Hub에서 못 받았거나 LXC nesting이 꺼져 있다. 후자면 Xquare에 nesting(필요하면 keyctl)을 요청한다"; fi

say "2) 폴더·태그"
chmod +x ./*.sh
install -d -m 700 backup
if [ -f tag.env ]; then echo "tag.env 있음: $(cat tag.env)"; else echo 'TAG=develop' > tag.env; echo "tag.env 만듦: TAG=develop"; fi

say "3) mysql.env"
if [ -f "$MYSQL_ENV" ]; then echo "$MYSQL_ENV 있음, 그대로 둔다"
else
  [ -d "$(dirname "$MYSQL_ENV")" ] || install -d -m 700 "$(dirname "$MYSQL_ENV")"
  ( umask 077; printf 'MYSQL_ROOT_PASSWORD=%s\n' "$(rand_hex 24)" > "$MYSQL_ENV" )
  echo "$MYSQL_ENV 만듦 (root 비밀번호를 새로 정함, 권한 600)"
fi

say "4) docker.env"
if [ -f "$APP_ENV" ]; then echo "$APP_ENV 있음, 그대로 둔다 (다시 만들려면 지우고 돌린다)"
else
  [ -f "$SRC_ENV" ] || die "원본 $SRC_ENV 가 없다"
  command -v python3 >/dev/null || die "python3가 없다: apt-get install -y python3"
  tmp="$APP_ENV.tmp"
  ( umask 077; SRC="$SRC_ENV" DST="$tmp" GEN="$(rand_hex 24)" python3 - <<'PY'
import os, re
from urllib.parse import urlparse

src, dst, gen = os.environ["SRC"], os.environ["DST"], os.environ["GEN"]
line_re = re.compile(r'^\s*(export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$')
def dropped(key):
    # 컨테이너에서는 DB·Redis를 compose가 정한 주소로 붙는다. 이 값들이 남으면 그걸 덮어쓴다
    return key in {"SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_USERNAME", "SPRING_DATASOURCE_PASSWORD"} \
        or key.startswith("SPRING_DATA_REDIS_")

unclear = []
def systemd_value(key, raw):
    # systemd EnvironmentFile의 값을 그대로 읽는다. $는 systemd에서 글자 그대로다.
    # 흔한 꼴(따옴표 없음, 바깥만 감싼 '...' 또는 "...")만 받고, 나머지는 사람이 보게 한다.
    q = raw[:1]
    if q in ("'", '"'):
        if len(raw) < 2 or raw[-1] != q or q in raw[1:-1].replace('\\"', ''):
            unclear.append(key); return raw
        inner = raw[1:-1]
        if q == '"':
            if re.search(r'\\[^"\\]', inner):
                unclear.append(key); return raw
            return re.sub(r'\\(["\\])', r'\1', inner)
        return inner
    if "\\" in raw or '"' in raw or "'" in raw:
        unclear.append(key)
    return raw

def compose_line(key, value):
    if "$" not in value and not re.search(r"[\s#'\"\\]", value):
        return f"{key}={value}"
    if "'" not in value:
        return f"{key}='{value}'"          # 작은따옴표: compose가 아무것도 치환하지 않는다
    esc = value.replace("\\", "\\\\").replace('"', '\\"').replace("$", "$$")
    return f'{key}="{esc}"'

out, values, notes = [], {}, []
with open(src) as f:
    lines = f.read().splitlines()
for line in lines:
    if line.lstrip().startswith(";"):          # systemd는 ;도 주석이다
        out.append("#" + line.lstrip()[1:])
        continue
    m = line_re.match(line)
    if not m:
        out.append(line)
        continue
    key, value = m.group(2), systemd_value(m.group(2), m.group(3))
    values[key] = value
    if dropped(key):
        out.append(f"# 도커 이전으로 주석 처리 (compose의 DB_HOST=mysql 등을 덮어써서): {key}=...")
        notes.append(f"{key} 주석 처리")
        continue
    out.append(compose_line(key, value))

def ensure(key, value, why):
    if value and not values.get(key):
        values[key] = value
        out.append(compose_line(key, value))
        notes.append(f"{key} 추가 ({why})")

if unclear:
    print("  다음 키의 값이 systemd만의 문법이라 그대로 옮기지 않았다. docker.env를 손으로 만든다: " + ", ".join(sorted(set(unclear))))
    raise SystemExit(2)

url = values.get("SPRING_DATASOURCE_URL", "")
if url.startswith("jdbc:"):
    path = urlparse(url[5:]).path.strip("/")
    if path and values.get("DB_NAME") and values["DB_NAME"] != path:
        # systemd에서는 URL이 이겼다. 실제로 쓰던 DB를 옮겨야 한다
        out[:] = [l for l in out if not re.match(r'^\s*(export\s+)?DB_NAME\s*=', l)]
        out.append(compose_line("DB_NAME", path))
        notes.append(f"DB_NAME을 {values['DB_NAME']} → {path} 로 바꿈 (SPRING_DATASOURCE_URL이 실제로 쓰던 DB)")
        values["DB_NAME"] = path
    ensure("DB_NAME", path, "SPRING_DATASOURCE_URL의 DB 이름")
ensure("DB_USERNAME", values.get("SPRING_DATASOURCE_USERNAME", ""), "SPRING_DATASOURCE_USERNAME 값")
ensure("DB_PASSWORD", values.get("SPRING_DATASOURCE_PASSWORD", ""), "SPRING_DATASOURCE_PASSWORD 값")
ensure("DB_PASSWORD", gen, "없어서 새로 만듦")

with open(dst, "w") as f:
    f.write("# /etc/jkymhs/jkymhs.env를 도커용으로 고친 복사본 (setup.sh가 만듦). 원본은 되돌리기용으로 그대로 둔다.\n")
    f.write("\n".join(out) + "\n")
for n in notes:
    print("  - " + n)
PY
  ) || { rm -f "$tmp"; die "docker.env를 만들지 못했다 (위 메시지 참고). 원본 jkymhs.env는 그대로다"; }
  chmod 600 "$tmp"
  mv "$tmp" "$APP_ENV"
  echo "$APP_ENV 만듦 (권한 600)"
fi

say "5) 이미지 미리 받기"
files=(--env-file "$APP_ENV" --env-file "$MYSQL_ENV" --env-file tag.env)
if docker compose -f compose.prod.yaml "${files[@]}" pull -q; then echo "앱·MySQL·Redis 이미지를 받았다"
else echo "이미지를 못 받았다. GHCR 패키지를 공개로 바꾸거나 sudo docker login ghcr.io 를 한 뒤 다시 돌린다"; fi

say "6) 점검"
./preflight.sh
