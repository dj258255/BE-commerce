# ADR-088. 핫 계정이 생기면 잔액 행을 분개마다 갱신하지 않고 한 집계기가 모아 반영한다. 하위 계정 분할은 만들지 않는다

- 상태: **채택**(조건부 설계 결정, 코드 변경 없음)
- 날짜: 2026-11-27
- 관련: 이슈 #494(측정 전 예측 · 기준과 댓글), #555(출금 계정 · 바로 맞는 읽기 · 동시성 보완), [ADR-025](ADR-025-ledger-balance-read-strategy.md)(잔액은 SUM, 스냅샷은 조건부),
  [ADR-004](ADR-004-stock-deduction-locking.md)(조건부 UPDATE),
  [37-결제-원장의-hot-entity와-처리량.md](../37-결제-원장의-hot-entity와-처리량.md),
  `LedgerHotEntityContentionMySqlTest`, `LedgerHotAccountMitigationMySqlTest`,
  원자료 `docs/performance/raw/20261127-h494-hot-account/`

## 맥락

- 지금 원장은 분개를 INSERT만 하고 잔액은 `SUM`으로 읽음(ADR-025)
  → 여러 거래가 같은 행을 갱신하는 자리가 지금은 없음
- ADR-025는 행 수가 실측 문턱을 넘으면 잔액 스냅샷을 만들기로 함
- 스냅샷을 분개마다 갱신하면 결제가 몰리는 판매자 계정의 잔액 행 하나에 쓰기가 줄을 섬

2026-09-22 측정(docs/37)
- 그 비용만 잼. 워커 8개가 같은 행을 갱신하면 서로 다른 행보다 처리량이 83% 낮았음
- 어떤 해법을 쓸지는 정하지 않음
- 결제 시스템 글들이 흔히 드는 해법은 둘

## 선택지

| 선택지 | 쓰기 | 잔액 읽기 | 잃는 것 |
|---|---|---|---|
| A. 한 행 갱신(지금 스냅샷을 만들면 생기는 모양) | 분개 트랜잭션 안에서 잔액 행 `UPDATE` | 한 행 | 같은 행에 쓰기가 직렬화됨 |
| B. 하위 계정 분할(SPLIT-k) | 하위 행 k개 중 하나를 골라 `UPDATE` | k행의 합 | 대사가 k배로 늘고 출금이 있으면 하위 행마다 잔고 검사가 필요함 |
| C. 버퍼 기장(BUFFER) | 분개만 `INSERT`, 한 집계기가 주기마다 모아 잔액 행에 한 번 반영 | 한 행(집계 주기만큼 늦음) | 잔액 행이 늦고 집계기가 멈추면 계속 늦어짐 |

## 측정

조건
- 09-22 하네스를 그대로 사용
- MySQL 8.4 별도 컨테이너, 워커 8, 워커당 200회, 트랜잭션 안 임계 구간 2ms, 수취(입금)만 있는 계정
- 한 실행 안에서 COLD(워커마다 다른 행) · HOT · SPLIT-4 · SPLIT-16 · BUFFER(집계 주기 100ms)를 5회 실행
- 회차마다 표를 새로 만듦
- 같은 맥의 다른 작업 때문에 COLD가 회차마다 1,015~1,631/s로 흔들림
  → 절대값 대신 같은 회차 COLD 대비 비율의 중앙값으로 판정(측정 전에 #494에 적은 방식)

| 모양 | COLD 대비 처리량 | COLD 대비 p95 | 잠금 대기(중앙값) | 잔액 반영 지연 | 최종 잔액 == 1,600 |
|---|---:|---:|---:|---:|---|
| COLD | 100% | 1.00배 | 0 | | 5/5 |
| HOT | 15.8% | 7.40배 | 1,599 | | 5/5 |
| SPLIT-4 | 50.9% | 3.33배 | 1,236 | | 5/5 |
| SPLIT-16 | 74.2% | 2.00배 | 513 | | 5/5 |
| BUFFER | 94.5% | 1.20배 | 0 | p95 113ms, 최대 163ms | 5/5 |

시작과 끝의 부하 평균은 5.4와 10.2

### 측정 전 예측과 실측

| 모양 | 예측(#494) | 실측 |
|---|---|---|
| HOT | COLD의 약 20% | 15.8% |
| SPLIT-4 | 50~70% | 50.9% |
| SPLIT-16 | 75~90% | 74.2%(0.8%p 벗어남) |
| BUFFER | 90% 이상, 반영 지연 p95 100~200ms | 94.5%, 113ms |

### 분할의 처리량이 낮은 이유

- SPLIT-k에서 한 워커가 고른 하위 행을 나머지 7개 워커 중 누군가 쥐고 있을 확률은 대략 `1 − (1 − 1/k)^7`
  → k=4이면 86.7%, k=16이면 36.3%로 계산됨
  → 잰 잠금 대기 비율은 1,236/1,600 = 77.3%와 513/1,600 = 32.1%
- 같은 식으로 워커 8개에서 충돌을 10% 아래로 내리려면 하위 행이 67개 넘게 필요(계산이고 재지 않음)
  → 잔액 읽기는 67행의 합이 됨

## 판정(측정 전 기준 그대로)

1. 모든 모양 모든 회차에서 최종 잔액 == 처리 건수 → 탈락 없음
2. COLD 대비 처리량 80% 이상과 p95 2배 이하 → BUFFER만 통과
   - SPLIT-16은 74.2%로 탈락
   - 같은 하네스의 다른 두 유효 실행에서도 77.8%와 74.0%로 80% 아래
3. 후보가 둘 이상일 때만 쓰는 우선순위라 적용하지 않음

## 보완 측정(2026-12-09, #555)

예측과 판정 기준은 측정 전에 #555에 적음. 자세한 표와 원자료 경로는 docs/37의 #555 절

출금이 있는 핫 계정(워커 8, 출금 1~10, 잔액 넉넉 / 끝에 모자람, 3회)
- false reject는 거절 직후 그 계정 전체 잔액이 출금액 이상인 거절(출금만 있어 잔액이 줄기만 하므로 엄밀)

| 모양 | COLD 대비 처리량(넉넉) | false reject(넉넉) | false reject(모자람) | 초과 출금 |
|---|---:|---:|---:|---:|
| HOT(한 행 조건부 UPDATE) | 16.4% | 0 | 0 | 0 |
| SPLIT-4(행마다 잔고 검사) | 51.6% | 0 | 97 | 0 |
| SPLIT-16 | 84.7% | 76 | 843 | 0 |
| BATCH(계정별 직렬 배치 쓰기) | 58.8% | 0 | 0 | 0 |

- 판정: 안전 기준은 모두 통과. BATCH는 해법 기준(70% 이상이고 SPLIT-16 이상)에 못 미침
- 결과를 본 뒤 워커 32로 더 잰 탐색에서 BATCH는 84.0%, false reject 0, SPLIT-16은 55.3%에 false reject 89
  → 판정은 바꾸지 않고 다시 볼 조건의 근거로만 씀

바로 맞는 잔액 읽기(버퍼 기장 위, 2ms마다 읽기, 3회)
- 스냅샷 먼저 따로 읽기는 undercount 4, 미반영 합 먼저는 overcount 9
- `WITH CONSISTENT SNAPSHOT` 안에서 둘 다 읽으면 944번 모두 이상 0 → 판정 기준 통과로 결정에 넣음
- 예측(p95 2ms 아래)은 빗나감. 2.9~3.0ms로 스냅샷 행만 읽을 때(1.2~1.3ms)의 약 2.3배

집계기 하나의 동시성(COLD · BUFFER, 3회)
- 워커 32에서 BUFFER는 COLD의 102.0%, 반영 지연 p95 124~129ms
- 워커 64에서 103.5%, p95 149~151ms → 기준(300ms 아래) 통과

측정 중 바깥 오염
- 같은 맥의 다른 세션이 Rust 빌드를 띄엄띄엄 돌림
- 2초마다 CPU 20% 넘는 빌드 프로세스를 세서 표본이 잡힌 실행은 버리고 다시 돌림(`*-contaminated-try*`)

## 결정

- 잔액 스냅샷을 만들게 되면 분개 트랜잭션 안에서 잔액 행을 갱신하지 않음
  → 분개는 지금처럼 INSERT만 함
  → 집계기 하나가 주기마다 모아 잔액 행에 한 번 반영
- 집계기는 비잠금 읽기로 고른 분개만 PK로 잠가 표시(아래 측정 결함 3)
- 바로 맞는 잔액이 필요한 읽기는 스냅샷 행과 아직 반영하지 않은 분개의 합을 `START TRANSACTION WITH CONSISTENT SNAPSHOT` 하나 안에서 읽음(#555)
  → 따로 읽으면 두 읽기 사이에 집계기가 커밋해 덜 세거나 더 셈
- 출금이 있는 계정은 한 행 조건부 UPDATE로 둠(#555)
  → 하위 행 분할은 잔액이 남아 있는데 거절하고 계정별 직렬 배치 쓰기는 기준 처리량에 못 미침
- 하위 계정 분할은 만들지 않음
- 지금 코드는 바꾸지 않음
  → 원장이 append-only와 SUM이라 핫 행이 없기 때문

## 대가

- 잔액 행이 집계 주기만큼 늦음
  → 주기 100ms에서 p95 113ms, 최대 163ms
- 출금(차감)이 있는 계정에는 쓸 수 없음
  → 늦은 잔액으로 잔고를 검사하면 초과 출금이 남
  → 출금 계정은 한 행 조건부 UPDATE(ADR-004 방식)로 두고 직렬화 비용을 감수(#555에서 COLD의 16.4%)
- 바로 맞는 잔액 읽기는 스냅샷 행만 읽을 때보다 약 2.3배 걸림(#555, p95 2.9~3.0ms 대 1.2~1.3ms)
- 집계기가 멈추면 잔액 행이 계속 늦어짐
  → 반영 안 된 분개 수와 가장 오래된 분개의 나이를 알림으로 봐야 함
  → 이 알림은 아직 없음

## 같은 쪽을 고른 외부 사례(2026-12-09 추가, #553 · #555에서 원문 확인)

- Uber "Zero-Sum by Design: 10 Years of Uber's Payments Platform"(2026-08-06)
  → "frequently updating the same ledger row posed a significant hurdle to serialized write performance"
  → 해법은 "a specialized, serialized batch-write mechanism", 결과는 "a 10x increase in throughput for these high-traffic entities"
- 기법의 세부는 Uber "Building High Throughput Payment Account Processing"(2026-03-05)
  → "group operations by user account into time-bounded batches (250 millisecond windows)", 조정은 Redis
  → 배치마다 계정을 한 번 읽고 "Applies all operations in the batch to the account state in memory", 쓰기는 "optimistic locking"
  → 하위 행 분할은 "complicates the single-balance concept and hot account detection"이라며 버림
  → 초과 출금이나 잔액 부족 처리는 원문에 없음
- 한 행에 분개마다 쓰지 않고 모아서 한 번 쓴다는 점에서 이 ADR의 버퍼 기장과 같은 방향이고 분할을 버린 것도 같음
- #555의 BATCH는 창 없이 앞 배치가 끝나면 모으는 모양이라 Uber의 250ms 창과 같은 구현이 아님
- 10배라는 수치는 Uber의 환경 값이라 이 ADR의 비율과 견주지 않음

## 다시 볼 조건

- 출금 계정에 동시 호출이 크게 늘면 계정별 직렬 배치 쓰기를 다시 측정(아래 #555 탐색 참고)
- 동시 쓰기가 64보다 크게 늘면 집계기 하나가 따라가는지 다시 측정
- 이 측정은 한 맥에서 다른 작업 부하 위에 실행했으므로 운영 하드웨어의 절대 처리량으로 읽지 않음

## 측정 결함 세 가지(판정 기준은 바꾸지 않음)

1. 첫 실행의 요약표가 모양마다 따로 중앙값 회차를 골라 COLD와 다른 모양의 회차가 섞임
   - 회차별 비율의 중앙값으로 수정
2. Gradle이 `-Dledger.hot.*`를 테스트 JVM에 넘기지 않아 모양을 고른 실행이 다섯 모양을 모두 측정
   - `measurementTest`가 넘기도록 수정
3. 버퍼의 쓰기는 INSERT뿐인데 잠금 대기가 1,000번 넘게 났고 반영 지연이 1.2초로 실행 시간 전체와 같았음
   - 처음에는 `(applied, id)` 인덱스 범위 잠금을 의심했으나 인덱스를 빼도 같아서 버림
   - 집계기 회차를 찍어 보니 1.2초 동안 두 번만 반영
   - 표가 작을 때 옵티마이저가 `UPDATE … WHERE id IN (…)`에 전체 훑기를 골랐음
   - REPEATABLE READ의 잠금 읽기가 아직 커밋 안 된 새 분개마다 기다리며 표 끝을 쫓아감
   - `FORCE INDEX (PRIMARY)`로 읽은 행만 잠그자 약 100ms마다 반영했고 잠금 대기는 0
   - 운영 집계기를 만들 때도 같은 함정이 있어 결정에 넣음

결함이 있던 실행의 원자료는 `raw/20261127-h494-hot-account/README.md`에 상태와 함께 보관

## 재현

```bash
./gradlew -p commerce measurementTest --tests '*LedgerHotAccountMitigationMySqlTest'
# 모양 · 회차 · 집계 회차 추적
./gradlew -p commerce measurementTest --tests '*LedgerHotAccountMitigationMySqlTest' \
  -Dledger.hot.shapes=COLD,BUFFER -Dledger.hot.rounds=1 -Dledger.hot.trace=true
# #555 출금 계정 · 바로 맞는 읽기 · 집계기 동시성
./gradlew -p commerce measurementTest --tests '*LedgerHotDebitExperimentTest'
./gradlew -p commerce measurementTest --tests '*LedgerHotAccountMitigationMySqlTest' \
  -Dledger.hot.shapes=COLD,BUFFER -Dledger.hot.workers=64 -Dledger.hot.rounds=3 \
  -Dspring.modulith.test.skip-optimizations=true
```
