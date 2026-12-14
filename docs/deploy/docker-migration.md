# 운영 서버를 도커(compose)로 옮기기

지금은 Xquare LXC 인스턴스 하나에 앱(systemd `jkymhs.service`), MySQL 8.4, Redis가 호스트에 직접 설치되어 있다.
이 문서는 셋을 모두 `deploy/compose.prod.yaml`로 옮기는 절차다(B안). DB 이름이 `jkymhs`가 아니면 명령의 `jkymhs`를 그 이름으로 바꾼다.

- 서비스가 멈추는 시간: 앱을 내린 뒤 DB를 덤프하고 복원하는 동안(데이터가 수백 MB 이하라 몇 분).
- 옮긴 뒤에도 호스트 MySQL 데이터(`/var/lib/mysql`)와 옛 jar는 2주 동안 지우지 않는다. 되돌릴 때 쓴다.
- 명령은 모두 서버에서 `sudo`가 되는 계정으로 실행한다.

## 바뀌는 것

| | 지금 | 옮긴 뒤 |
|---|---|---|
| 앱 | systemd가 `/opt/jkymhs/app.jar` 실행 | `ghcr.io/jkymhs/jkymhs-backend:<커밋>` 컨테이너 |
| MySQL | 호스트, 127.0.0.1:3306 | 컨테이너 `mysql`, 볼륨 `jkymhs_mysql-data`, 밖으로 포트 안 엶 |
| Redis | 호스트, 127.0.0.1:6379 | 컨테이너 `redis`, 볼륨 `jkymhs_redis-data` |
| 앱이 DB에 붙는 주소 | `localhost` | `mysql`, `redis` (compose가 덮어씀) |
| 배포 | jar 복사 후 `systemctl restart` | `sudo ./deploy.sh <커밋>` |
| 로그 | `journalctl -u jkymhs` | `docker compose ... logs app` |
| 환경변수 | `/etc/jkymhs/jkymhs.env` | 복사해서 고친 `/etc/jkymhs/docker.env` + `/etc/jkymhs/mysql.env`(MySQL root 비밀번호, 앱에는 안 넘김). 원본 `jkymhs.env`는 되돌리기용으로 그대로 둔다 |

CI가 develop push마다 이미지를 만들어 두 태그로 올린다: 커밋 앞 7자리(예: `2a4efe4`)와 `develop`.

## 0. 준비 (서비스 영향 없음)

### 도커가 도는지

LXC 안에서 도커를 쓰려면 Proxmox에서 이 인스턴스에 nesting(keyctl도 필요할 수 있음)이 켜져 있어야 한다.

```bash
sudo apt-get update && sudo apt-get install -y docker.io docker-compose-v2
sudo docker run --rm hello-world
```

`hello-world`가 안 뜨면 여기서 멈추고 Xquare 운영 쪽에 nesting을 요청한다.

```bash
sudo docker info | grep -i 'storage driver'   # overlay2면 된다. vfs면 이미지가 디스크를 몇 배로 먹으니 멈추고 알아본다
```

### 디스크와 메모리

```bash
df -h /                       # 이미지(약 1GB)와 DB 복사본이 들어갈 여유가 있는지
sudo du -sh /var/lib/mysql    # 옮길 DB 크기
free -h
```

전체 메모리 4GB를 컨테이너 제한으로 나눠 둔다: MySQL 1GB, Redis 256MB, 앱 1.6GB.
이전하는 동안에는 호스트 MySQL과 컨테이너 MySQL이 함께 떠 있지만, 호스트 앱은 내려가 있어서 버틴다.
LXC 안에서는 도커가 메모리 제한을 못 거는 경우가 있다. 컨테이너를 띄운 뒤 `sudo docker stats --no-stream`의 LIMIT 칸이 1GiB·256MiB·1.6GiB로 보이는지 확인한다.

### 8080 포트

Xquare 프록시(10.0.1.10)가 이 서버의 8080으로 들어온다. 도커가 연 포트는 ufw 같은 방화벽 규칙을 거치지 않는다.
`sudo ufw status`로 지금 8080을 특정 주소만 받게 막아 두었는지 본다. 막아 두었다면 옮긴 뒤에도 같게 하려면 `DOCKER-USER` 체인에 규칙을 넣어야 한다. 막은 게 없으면 할 일 없다.

### 이미지를 받을 권한

GHCR 패키지는 처음에 비공개다. 둘 중 하나를 한다.

- 패키지를 공개로 바꾼다. 이미지에는 비밀값이 없다(비밀값은 실행할 때 env 파일로 넣는다).
  GitHub → JKYMHS 조직 → Packages → jkymhs-backend → Package settings → Change visibility.
- 또는 서버에서 `read:packages` 권한만 있는 토큰으로 로그인한다.
  `sudo docker login ghcr.io -u <GitHub 아이디>` 하고, 비밀번호 칸에 토큰을 넣는다.

### 파일 두기

저장소의 `deploy/` 세 파일을 서버 `/opt/jkymhs/`에 둔다.

```bash
# 내 PC에서
scp -P 2222 deploy/compose.prod.yaml deploy/deploy.sh deploy/backup.sh jkymhs:/tmp/
# 서버에서
sudo mv /tmp/compose.prod.yaml /tmp/deploy.sh /tmp/backup.sh /opt/jkymhs/
sudo chmod +x /opt/jkymhs/deploy.sh /opt/jkymhs/backup.sh
sudo install -d -m 700 /opt/jkymhs/backup   # 덤프를 둘 곳, root만 읽는다
```

### 도커용 env 파일 만들기

systemd가 쓰는 `/etc/jkymhs/jkymhs.env`는 건드리지 않는다. 옮기는 동안에도 호스트 앱이 그 파일로 뜰 수 있어야 하고, 되돌릴 때도 그대로 쓴다.
복사본을 만들어 도커에 맞게 고친다.

```bash
sudo install -m 600 /etc/jkymhs/jkymhs.env /etc/jkymhs/docker.env
sudo nano /etc/jkymhs/docker.env
```

- 컨테이너 MySQL의 root 비밀번호는 `docker.env`가 아니라 따로 둔다(앱 컨테이너에 넘어가지 않게).
  ```bash
  echo 'MYSQL_ROOT_PASSWORD=<새로 정한 긴 값>' | sudo tee /etc/jkymhs/mysql.env >/dev/null
  sudo chmod 600 /etc/jkymhs/mysql.env
  ```
- compose는 값 안의 `$`를 변수로 읽는다. `docker.env`의 비밀번호·키에 `$`가 있으면 `$$`로 바꿔 적는다(원본 `jkymhs.env`는 그대로 둔다).
- `DB_PASSWORD`가 있는지 확인한다. 컨테이너 MySQL의 앱 계정(`DB_USERNAME`, 기본 `jkymhs`)이 이 비밀번호로 만들어진다.
  이 값과 `MYSQL_ROOT_PASSWORD`는 볼륨이 비어 있을 때 처음 한 번만 쓰인다. 나중에 바꾸려면 `docker.env`·`mysql.env`와 함께 DB 안에서도 `ALTER USER`로 바꾼다.
- `docker.env`에 `SPRING_DATASOURCE_URL`이나 `SPRING_DATA_REDIS_HOST`가 있으면 지운다. 이 값이 compose의 `DB_HOST=mysql`보다 우선해서 컨테이너가 호스트 DB를 찾게 된다.
- 다른 값이 `localhost`를 가리키면(예: `MAIL_HOST=localhost`) 컨테이너 안에서는 닿지 않는다. 그런 값은 따로 정리한다.
- `TOUR_IMPORT_CSV_DIR`가 있으면 compose의 `app`에 그 폴더를 읽기 전용으로 붙여야 한다(`volumes: - /그경로:/그경로:ro`). 비어 있으면 할 일 없다.

### 이미지 미리 받고 DB 컨테이너 먼저 띄우기

컨테이너 MySQL·Redis는 포트를 밖으로 열지 않아서, 호스트 MySQL·Redis와 부딪히지 않고 같이 떠 있을 수 있다.

```bash
cd /opt/jkymhs
export TAG=develop
dc() { sudo -E docker compose -f compose.prod.yaml --env-file /etc/jkymhs/docker.env --env-file /etc/jkymhs/mysql.env "$@"; }
dc pull
dc up -d mysql redis
dc ps        # mysql, redis가 healthy인지
```

## 1. 옮기기 (여기서부터 서비스가 멈춤)

Redis는 비운 채로 시작한다. 들어 있던 값은 인증 코드(5분), 로그인 잠금(10분), 추천 진행 상태(1시간), TourAPI 하루 호출 수 같은 짧은 값뿐이다.
하루 호출 수가 0부터 다시 세지므로, 그날 새벽 동기화가 끝난 뒤(04시 이후)에 옮기면 그날 한도를 넘을 일이 없다.

```bash
cd /opt/jkymhs
set -o pipefail   # 덤프가 실패하면 그 줄도 실패로 끝나게
dc() { sudo -E docker compose -f compose.prod.yaml --env-file /etc/jkymhs/docker.env --env-file /etc/jkymhs/mysql.env "$@"; }

# 1) 앱을 내려 쓰기를 멈춘다
sudo systemctl stop jkymhs

# 2) 호스트 DB 덤프 (root는 auth_socket이라 sudo로 바로 들어간다)
f=/opt/jkymhs/backup/host-$(date +%Y%m%d-%H%M).sql.gz
sudo mysqldump --single-transaction --routines --triggers --events --set-gtid-purged=OFF jkymhs \
  | gzip | sudo tee "$f" >/dev/null && echo "덤프 성공"
sudo gunzip -t "$f" && sudo ls -lh "$f"   # 깨지지 않았는지, 크기가 수 MB 이상인지

# 3) 컨테이너 DB로 복원 (위에서 만든 그 파일 하나만)
sudo gunzip -c "$f" | dc exec -T mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE"' && echo "복원 성공"
```

"덤프 성공"·"복원 성공"이 안 찍히면 다음 단계로 가지 말고, `sudo systemctl start jkymhs`로 앱을 다시 올린 뒤 원인을 본다.

### 행 수 비교

양쪽 표마다 행 수를 세서 다른 줄이 없어야 한다.

```bash
sudo mysql -N jkymhs -e "select concat('select ''',table_name,''', count(*) from \`',table_name,'\`;') from information_schema.tables where table_schema='jkymhs' order by table_name" > /tmp/count.sql
sudo mysql -N jkymhs < /tmp/count.sql > /tmp/count-host.txt
dc exec -T mysql sh -c 'mysql -N -uroot -p"$MYSQL_ROOT_PASSWORD" jkymhs' < /tmp/count.sql 2>/dev/null > /tmp/count-docker.txt
diff /tmp/count-host.txt /tmp/count-docker.txt && echo "행 수 같음"
```

### 앱 띄우기

```bash
sudo ./deploy.sh develop      # 또는 특정 커밋: sudo ./deploy.sh 2a4efe4
```

`deploy.sh`는 앱이 HTTP로 응답할 때까지 최대 2분 기다리고, 응답이 없으면 로그를 보여 주고 실패로 끝난다.

밖에서 `https://edgl.dsmhs.kr`로 로그인, 목록, 일정 저장까지 한 번씩 해 본다.

## 2. 정리 (앱이 잘 돌면)

```bash
# 호스트 서비스를 끄고 부팅 때도 안 뜨게 한다 (데이터 폴더는 남겨 둔다)
sudo systemctl disable jkymhs
sudo systemctl disable --now mysql redis-server

# 매일 03:30 컨테이너 DB 백업, 7일 보관
( sudo crontab -l 2>/dev/null; echo '30 3 * * * /opt/jkymhs/backup.sh >> /opt/jkymhs/backup/backup.log 2>&1' ) | sudo crontab -
```

2주 동안 문제가 없으면 `/var/lib/mysql`, `/opt/jkymhs/app.jar`, `mysql-server`·`redis-server` 패키지를 지워도 된다.

## 되돌리기

- **새 이미지만 문제일 때:** 이전 커밋 태그로 바꾼다. `sudo ./deploy.sh <이전 커밋 7자리>`
- **도커 자체를 되돌릴 때 (이전 직후):** 원본 `jkymhs.env`는 손대지 않았으니 그대로 다시 켜면 된다.
  ```bash
  cd /opt/jkymhs
  dc() { sudo -E docker compose -f compose.prod.yaml --env-file /etc/jkymhs/docker.env --env-file /etc/jkymhs/mysql.env "$@"; }
  dc stop app
  sudo systemctl enable --now mysql redis-server jkymhs
  ```
  옮긴 뒤 컨테이너 DB에 새로 쌓인 데이터는 호스트 DB에 없다. 며칠 지난 뒤라면 컨테이너 DB를 덤프해서 호스트로 복원한 다음 되돌린다.

## 평소에 쓰는 명령

```bash
cd /opt/jkymhs
dc() { sudo -E docker compose -f compose.prod.yaml --env-file /etc/jkymhs/docker.env --env-file /etc/jkymhs/mysql.env "$@"; }
sudo ./deploy.sh develop     # 최신 develop 이미지로 바꾸기
dc ps                        # 상태
dc logs -f --tail 100 app    # 앱 로그
dc exec mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" jkymhs'   # DB 접속
sudo ./backup.sh             # 지금 바로 백업
```
