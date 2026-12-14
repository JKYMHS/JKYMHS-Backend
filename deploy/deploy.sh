#!/usr/bin/env bash
# 서버에서 앱 이미지를 바꾼다. 사용법: sudo ./deploy.sh [태그]   (태그를 안 주면 develop)
#   sudo ./deploy.sh 8bcb1e6   → 그 커밋 이미지로 바꾸기 (되돌리기도 같은 방법)
# 쓴 태그는 tag.env에 남긴다. 나중에 compose를 다시 올려도 그 태그가 유지된다.
set -euo pipefail
cd "$(dirname "$0")"

tag="${1:-develop}"
compose() {
  local files=(--env-file "${APP_ENV_FILE:-/etc/jkymhs/docker.env}"
               --env-file "${MYSQL_ENV_FILE:-/etc/jkymhs/mysql.env}")
  [ -f tag.env ] && files+=(--env-file tag.env)
  docker compose -f compose.prod.yaml "${files[@]}" "$@"
}

# 이미지를 먼저 받아 본다. 실패하면 tag.env를 바꾸지 않고 끝난다.
TAG="$tag" compose pull app
echo "TAG=$tag" > tag.env
compose up -d
echo "배포한 태그: $tag"

# 앱이 HTTP로 응답할 때까지 최대 2분 기다린다 (목록 API는 파라미터 없이 400을 준다)
deadline=$((SECONDS + 120))
while (( SECONDS < deadline )); do
  code=$(curl -s -o /dev/null -w '%{http_code}' --connect-timeout 2 --max-time 5 \
    'http://localhost:8080/api/contents?page=0&size=1' || true)
  if [ "$code" != "000" ] && [ "${code:0:1}" != "5" ]; then
    echo "앱 응답 확인: HTTP $code"
    compose ps
    exit 0
  fi
  sleep 3
done
echo "앱이 2분 안에 응답하지 않았습니다. 로그:" >&2
compose logs --tail 80 app >&2
exit 1
