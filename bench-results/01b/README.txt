과제 01b: CSV 전체 적재의 소개 정보 반영을 청크 batch로 묶기

대상: TourCsvImporter.importFrom (contents.csv 32,547건 + content_details.csv 소개 정보)
기준 브랜치: perf/01-rewrite (0e22155, 운영 URL에 rewriteBatchedStatements=true)
작업 브랜치: perf/01b-intro-batch
  4b0ef47 test: 측정 테스트 (IntroBatchBench)          -> before.tsv
  8a031c0 perf: 소개 정보 반영 청크 batch화            -> after.tsv
실행: ./gradlew bench --no-daemon --tests 'com.jkymhs.backend.bench.IntroBatchBench'
환경: Testcontainers mysql:8.4 (이 테스트 JVM 전용 컨테이너), JDK 21, 8 CPU, 힙 2g,
      JDBC URL은 application.yml 원문(rewriteBatchedStatements=true)에 컨테이너 주소만 채움
회차: 워밍업 1 + 측정 3, 시간은 중앙값. 카운터는 마지막 측정 회차의 SHOW GLOBAL STATUS 차이.

바꾼 것
- 전: 소개 정보 약 16,100건을 ContentService.applyIntro로 한 건씩 반영.
      건마다 SELECT(종류 확인) + UPDATE contents + INSERT .. ON DUPLICATE KEY UPDATE content_details,
      건마다 트랜잭션 1개(커밋 1번).
- 후: ContentService.applyIntros(List<IntroUpdate>) 추가. 1,000건 청크마다
      종류를 IN (...)으로 한 번 읽고, UPDATE contents(축제/장소)와 content_details upsert를
      JdbcTemplate.batchUpdate로 보내고, 청크마다 한 번 커밋.
      applyIntro(단건, 동기화 배치·상세 갱신이 씀)는 applyIntros(1건)에 위임해 같은 코드 경로를 탄다.
      적재기에서 미리 하던 전체 findTypes 조회는 applyIntros 안의 청크 조회로 대체했다.

결과 (시간은 잠정: 같은 기계에서 다른 측정이 동시에 돌았다. 카운터·행 수는 확정)

                        최초 전체 적재                 재적재
                        전          후                 전          후
시간 중앙값 (잠정)      352,298 ms  8,373 ms           361,515 ms  4,535 ms
  min~max (잠정)        315~362 s   6.6~8.8 s          351~425 s   4.3~4.6 s
Questions               96,924      16,628             96,861      16,575
Com_select              16,205      158                16,200      157
Com_insert              16,089      107                16,036      54
Com_update              16,122      16,122             16,123      16,123
Com_commit              16,163      58                 16,163      58
Handler_write           49,696      49,696             49,643      49,643
Handler_update          16,122      16,122             48,670      48,670
Handler_commit          112,993     32,699             96,796      32,484

읽는 법
- Com_select·Com_insert·Com_commit이 건수 단위에서 청크 단위로 줄었다 (커밋 16,163 -> 58).
- Com_update·Questions에 남은 약 16,100은 batch UPDATE 때문이다. rewriteBatchedStatements=true에서
  Connector/J는 batch INSERT는 다중 VALUES 한 문장으로 합치지만, batch UPDATE는 ';'로 이은
  multi-statement로 보낸다. 왕복은 청크마다 한 번이지만 서버는 문장을 하나씩 센다.
- Handler_write·Handler_update(실제 행 쓰기)는 전·후가 같다: 쓰는 행은 그대로이고 문장·왕복·커밋만 줄었다.
- Handler_commit은 커밋 수에 비례해 줄었다 (트랜잭션 수 감소).

정합성 확인 (확정)
- 회차마다 적재 직후 지문을 계산해 첫 회차 값과 같다고 assert한다 (최초 4회·재적재 4회 모두 통과).
  지문 = contents 행 수 / DISTINCT id / intro_fetched_at 채워진 행 수 / 내용 해시,
         content_details 행 수 / DISTINCT content_id / 내용 해시, content_images 행 수.
  내용 해시: information_schema에서 컬럼을 읽어 적재 시각 컬럼(created_at, updated_at,
  intro_fetched_at, fetched_at, overview_fetched_at)만 빼고, 행마다 MD5(모든 컬럼, NULL 구분)의
  앞 60비트를 더한 값.
- 전·후 지문이 글자 그대로 같다:
  contents=32547/distinct=32547/intro_fetched=16121/hash=32547:18791172016504138163282;
  details=15999/distinct=15999/hash=15999:9212160283604107618652;images=0
- 재적재를 4번 반복해도 행 수·DISTINCT·해시가 그대로다 (중복 0).
- 같은 id가 CSV에 두 번 와도 batch는 목록 순서대로 실행되므로 이전처럼 나중 값이 남는다.

기존 테스트
- ./gradlew test --no-daemon (8a031c0): 640개 통과, 실패·건너뜀 0.
- 동기화 배치(TourSyncJob의 detailIntro2·detailCommon2 경로)는 applyIntro(단건 위임)를 그대로 쓰며,
  TourSyncJobTest·ContentServiceTest·TourCsvImporterTest·ContentDetailApiTest·ContentListApiTest 통과.

남은 한계
- 시간은 다른 측정과 기계를 나눠 쓴 상태라 잠정이다. 카운터 비교가 주 근거다.
- batch UPDATE는 서버 기준 문장 수(Com_update)를 줄이지 못한다. 줄이려면 임시 테이블 + UPDATE JOIN이나
  INSERT .. ON DUPLICATE KEY UPDATE로 바꿔야 하는데, contents에 없는 행을 만들 위험이 있어 이번 범위 밖이다.
- 측정 데이터에 content_images는 없다 (images=0). 적재기가 이미지를 쓰지 않기 때문이다.
- 청크 하나가 실패하면 그 청크만 롤백되고 앞 청크는 남는다 (전에는 건 단위). 재적재가 멱등이라
  다시 돌리면 같은 결과가 된다.
