# 05 방문 확인 메일 선점 · AI 일일 한도 동시성

- 브랜치: `perf/05-mail-claim` (기준 `perf/base` a7d156f)
  - d50321e 측정 테스트 (`VisitCheckMailBench`, `AiDailyLimitBench`)
  - 8e087aa 수정
- 측정 전용 브랜치: `perf/05-ai-limit-nolock` (d50321e + 회원 행 잠금 제거, 합치지 않음)
- 원본 출력: `before.txt`(수정 전), `after.txt`(수정 후), `ai-limit-nolock.txt`(잠금 뺀 버전)
- 표시: **확정** = 결정적 수치(발송 수, SQL 수, 통과 건수). **잠정** = 시간. 같은 기계에서 다른 측정 5개가 함께 돌아 부하 평균이 약 8이었다.

## 05-A 방문 확인 메일 (S6)

조건: 발송 대상 여행 100건(회원 100명), 메일 서버는 목(1건에 5ms, 받는 사람별 호출 수 기록), 회차 5.
SQL 수는 Hibernate statistics의 prepared statement 수이고, 잡 실행 기록용 4문장이 들어 있다.

| 항목 | 수정 전 | 수정 후 | 구분 |
|---|---|---|---|
| 잡 2개 동시 실행 시 실제 발송 수 | 200 (5회 모두) | 100 (5회 모두) | 확정 |
| 중복 발송 (두 번 받은 여행) | 100 / 100 | 0 / 100 | 확정 |
| 잡 1개 SQL 수 (여행 100건) | 604 | 107 | 확정 |
| 여행당 SQL 수 | 6.04 | 1.07 | 확정 |
| 잡 2개 동시 SQL 수 | 1186~1193 | 214 | 확정 |
| 잡 1개 시간 (중앙값) | 약 4.5 s | 약 3.9 s | 잠정 |
| 잡 2개 동시 총 시간 (중앙값) | 4591 ms | 3143 ms | 잠정 |

수정 전에는 여행 1건마다 `plan_items` 수 1번, 동의 2번, 회원 1번, 발송 표시용 조회와 UPDATE 2번으로 6문장이 나갔다.
수정 후에는 대상 조회 1번, 장소 수 1번(IN), 동의 1번(IN·GROUP BY), 회원 이메일 1번(IN)에 여행마다 선점 UPDATE 1번이 나간다.

수정 내용
- 선점: 메일을 보내기 전에 `UPDATE trips SET visit_email_sent_at=? WHERE id=? AND visit_email_sent_at IS NULL`을 실행한다. 바뀐 행이 1개일 때만 보낸다. 다른 실행이 먼저 선점했으면 건너뛴다.
- 실패 시 되돌림: SMTP 실패(그 밖의 런타임 예외 포함)면 `... SET visit_email_sent_at = NULL WHERE id=? AND visit_email_sent_at=<내가 찍은 시각>`으로 선점을 푼다. 그래서 다음 실행에서 다시 보낸다. 비교할 시각은 초 단위로 잘라서 DB 소수 초 반올림 때문에 어긋나지 않게 했다.
- 묶음 조회: `VisitCheckService.filterEligible`(기존 `PlanItemRepository.countByPlanIds`를 재사용), `UserConsentService.findUserIdsAgreedToAll`, `UserService.getEmails`.

## 05-B AI 일일 한도 (A7)

develop(=perf/base)에는 이미 동시성 처리가 있다. `RecommendationService.submit`이 트랜잭션 안에서 `userService.getByIdForUpdate`로 회원 행을 `SELECT ... FOR UPDATE`한 다음 횟수를 센다. 그래서 production 코드는 고치지 않았다.
측정 방법: 한 회원이 조건이 서로 다른 요청 20개를 동시에 보낸다. 같은 조건이면 10초 중복 묶기에 걸리므로 출발지 이름을 다르게 했다. 한도는 10이고, AI는 테스트 mock(항상 DONE)이라 FALLBACK이 한도에서 빠지는 일이 없다. 회차는 5.

| 버전 | 회차별 202 통과 | 한도 초과 통과 (5회 합) | 그 밖의 응답 | 구분 |
|---|---|---|---|---|
| 현재 (회원 행 잠금) | 10, 10, 10, 10, 10 | **0** | 429 × 10/회 | 확정 |
| 잠금 제거 (`perf/05-ai-limit-nolock`) | 10, 14, 11, 19, 11 | **15** (최대 한 회차 9건 초과) | 1회차는 503 × 10: `users` UPDATE(rememberCompanion) 교착 상태 | 확정(발생 여부), 건수는 실행마다 다름 |

잠금이 없으면 각 트랜잭션이 커밋 전 스냅샷으로 횟수를 세서 한도를 넘는다. 게다가 마지막의 `users` UPDATE끼리 교착 상태가 생겨 503으로 끝나는 요청도 나온다. 현재 버전은 횟수 세기와 넣기가 회원 단위로 직렬화돼서 정확히 10건만 통과한다.

## 남은 한계

- 선점 뒤 발송 전에 프로세스가 죽으면 `visit_email_sent_at`이 찍힌 채로 남아 그 여행은 메일을 못 받는다(최대 1회 발송 쪽을 택함). 이걸 줄이려면 "발송 중" 상태와 타임아웃 회수가 필요하다.
- 선점 UPDATE는 JPQL 벌크 쿼리라 영속성 컨텍스트를 거치지 않는다. Trip에는 `@DynamicUpdate`가 없어서, 같은 순간 사용자 요청이 그 여행을 읽고 다른 컬럼을 고쳐 flush하면 전체 컬럼 UPDATE로 `visit_email_sent_at`이 덮어써질 수 있다. 이 위험은 수정 전에도 같았다.
- 여행마다 선점 UPDATE 1번(트랜잭션 1개)은 남는다. 여러 건을 한 번에 선점하는 방식으로 바꾸면 SQL은 더 줄지만, 어느 행을 내가 선점했는지 다시 읽어야 한다.
- 시간 수치는 다른 일꾼 5개와 같은 기계에서 잰 값이라 참고용이다. 수정 후 단독 실행이 3.9s인 것은 선점 트랜잭션 커밋 100번의 대기가 대부분으로 보이며, 조용한 기계에서 다시 재야 한다.
- 05-B는 MockMvc로 잰 것이라 서블릿 스레드 풀 제한은 반영하지 않았다. 행 잠금은 DB에서 걸리므로 인스턴스가 여러 개여도 같게 동작한다.
