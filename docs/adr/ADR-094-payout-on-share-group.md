# ADR-094. 정산 지급은 share group으로 소비하고, fencing token은 우리 DB 선점 행에서 만든다

- 상태: **채택**(정산을 떼어 지급을 Kafka 소비로 할 때 적용. 지금 main은 인프로세스라 바뀌는 코드 없음)
- 날짜: 2026-12-10
- 관련: 이슈 #553 · #555 · #557, [ADR-092](ADR-092-payout-consumer-fencing-and-lookup.md)(소비 방식과 토큰 출처를 이 ADR이 바꿈. 넘겨받을 때 조회는 그대로),
  `PayoutShareGroupExperimentTest`, [결과](../performance/payout-zombie.md)

## 맥락

- 지급은 순서가 필요 없고 은행 API가 느리다(실험에서 100ms). partition보다 많은 consumer를 붙이고 싶은 자리다
- #553은 share group(KIP-932)의 처리량이 consumer group partition 1의 3배 이상이면 바꿀 이유가 된다고 정하고 쟀다. 2.7~2.8배로 탈락했고 ADR-092는 consumer group을 유지했다
- #555는 ack 방식 세 가지로 다시 재 2.82~2.93배였다. 한 건 처리 시간은 두 그룹이 같았고 모자란 몫은 처리 시간 밖에 있었다. 원인은 재지 않았다

## #557에서 잰 것

예측과 판정 기준은 측정 전에 #557에 적었다. 측정은 맥(테스트 · consumer JVM)과 colima VM(브로커 4.4.0 · MySQL)에서 했다. 원자료는 `docs/performance/raw/20261210-h557-share-idle-mac/`이다.

### 미리 정한 칸: 빈 시간은 어디에 있나

- consumer는 빈 poll마다, 배치 사이 빈 시간을 배치마다 찍었다. 브로커 JMX는 생산 직후와 전부 지급된 순간 두 장을 찍어 그 구간 차이를 냈다
- 칸마다 깨끗한 행이 1~2개라 중앙값은 내지 않고 12개 행 전부의 범위를 적는다

| 기준 | 결과 | 판정 |
|---|---|---|
| (가) 빈 poll이 배치 사이 빈 시간의 80% 이상을 설명 | 배치 사이 빈 시간이 건당 0.0ms(12행 모두) | 예측 틀림. 설명할 빈 시간이 없음 |
| (나) 브로커 쪽 원인 | ShareFetch 건당 1.00~1.02번, purgatory 대기 0.0~2.0ms, 만료 0~4 | 세 이름 어디에도 안 맞음 |
| (다) `fetch.max.wait.ms` 50 | 23.9~24.4건/s로 500과 같음 | 설정으로 못 줄임 |

- 모든 행에서 생산 뒤 첫 처리까지 2.0~2.2초가 걸렸다. 네 consumer가 같은 ms에 첫 건을 처리했다

### 결과를 본 뒤 더한 칸: 생산 전에 assignment를 기다리면

- 칸과 기준은 본 측정 전에 #557 댓글로 적었다
- consumer 로그 시각: `subscribe()` 직후 첫 heartbeat에서 epoch 2 · STABLE이지만 assignment는 `[]`, coordinator가 준 heartbeat 간격 5000ms, 5.2초 뒤 다음 heartbeat에서 epoch 5와 partition을 받는다
- 측정 장치는 share consumer에 assignment 콜백이 없어 `subscribe()` 뒤 3초만 기다리고 생산했다. 남은 약 2.2초가 처리량에 들어갔다

| consumer 4, partition 1 | 깨끗한 행 | 건/s 중앙값 | group P1 대비 | 시작 지연 중앙값 |
|---|---:|---:|---:|---:|
| consumer group P1 | 4/5 | 8.4 | 1.00배 | |
| consumer group P4 | 5/5 | 28.9 | 3.44배 | |
| share SYNC1, 3초만 기다림 | 5/5 | 23.8 | 2.83배 | 2,177ms |
| share IMPLICIT1, 3초만 기다림 | 5/5 | 24.4 | 2.90배 | 2,144ms |
| share BATCH10, 3초만 기다림 | 5/5 | 24.8 | 2.95배 | 2,147ms |
| share SYNC1, assignment까지 기다림 | 5/5 | 32.5 | 3.87배 | 13ms |
| share IMPLICIT1, assignment까지 기다림 | 5/5 | 32.4 | 3.86배 | 13ms |
| share BATCH10, assignment까지 기다림 | 5/5 | 33.1 | 3.94배 | 13ms |

- 판정: assignment를 기다리면 세 방식 모두 3배 이상. #553 · #555의 탈락은 측정 장치 탓이다
- 판정: 3초 칸의 시작 지연 약 2.1초, assignment 칸 13ms. 시작 지연이 처리량 차이의 원인이다
- 건당 처리 시간(약 123ms)으로 계산한 상한 4 × 1000 / 123 ≈ 32.5건/s에 거의 붙는다. consumer group P4가 이보다 낮은 것은 key hash가 고르지 않아서다(가장 많이 받은 partition 54~60건)
- 이중 지급 · 누락은 모든 행 0
- consumer 2 · 8에서 #555가 본 상한 대비 84% · 59%도 고정된 약 2초를 consumer마다 100 · 25건에 나눠 얹은 모양과 맞는다(직접 다시 재지는 않음)

## 결정

- 지급을 Kafka 소비로 뗄 때 share group을 쓴다
- ack는 `share.acknowledgement.mode=explicit`, `share.acquire.mode=record_limit`, `max.poll.records=1`로 한 건씩 획득하고 건마다 `acknowledge` 뒤 `commitSync`(실험의 SYNC1)
  - 처리량은 세 방식이 같았다(32.4~33.1건/s)
  - BATCH10은 얼어붙은 consumer 하나가 lock을 열 건까지 쥔다
  - implicit는 commit 없이 `poll()`만 불러도 받은 레코드를 모두 처리 성공으로 ack한다(4.4.0 `KafkaShareConsumer` 문서). 실패한 지급을 `RELEASE`로 돌려줄 자리가 없다
- fencing token은 Kafka가 아닌 우리 DB 선점 행이 넘겨받을 때마다 1씩 올려 만든다. 프로토콜에 fencing이 없기 때문이다(#553 S7 실험에서 0 · 0 · 0)
- 남의 선점을 넘겨받을 때는 먼저 조회한다(ADR-092 L7 그대로)
- 늦은 ack 오류를 좀비 감지로 쓰지 않는다. 후임이 먼저 ack하면 브로커가 오류 없이 건너뛴다(#553)
- 넘겨받기는 consumer가 partition보다 많을 때만 생긴다. 배치 조건으로 적는다(#553)
- consumer를 "일할 준비가 됨"으로 세는 기준은 `subscribe()`가 아닌 assignment 수신이다. 배포 · 확장 뒤 처리량을 볼 때도 같다

## 선행 조건과 대가

- kafka-clients를 4.x로 올려야 한다. 지금 앱은 Spring Boot 3.4.2가 고정한 3.8.1이고 실험의 share consumer는 따로 붙인 4.4.0이다. 브로커는 4.2.0 이상(share group production-ready)
- 새 consumer는 합류 뒤 heartbeat 한 번(`group.share.heartbeat.interval.ms` 기본 5,000ms)이 지나야 partition을 받았다. 배포 · 확장 직후 몇 초는 새 consumer가 일하지 않는다
- 단일 브로커 환경에서는 공유 상태 토픽 복제 수(기본 3)를 1로 내려야 레코드를 받는다. 안 내리면 consumer는 STABLE인 채 빈 poll만 하고 오류는 브로커 로그에만 남는다(#553)
- 쫓겨나는 시간을 session이 아닌 레코드 lock(`share.record.lock.duration.ms`)이 정한다. lock이 짧으면 느린 은행 호출 중에 재배달이 생기고 길면 죽은 consumer의 건이 늦게 돈다

## 다시 볼 조건

- 판매자별 지급 순서가 필요해지면 share group은 쓸 수 없다(순서를 보장하지 않음)
- kafka-clients 4.x 승격이 막히면 그동안은 consumer group과 partition 늘리기로 둔다
- 브로커가 첫 heartbeat에서 바로 assignment를 주게 바뀌면 배포 직후 지연을 다시 잰다

## 재현

```bash
./gradlew -p commerce experimentTest --tests '*PayoutShareGroupExperimentTest.shareIdle' --rerun \
  -Dspring.modulith.test.skip-optimizations=true -Dzb.jmx.port=19999 -Dzb.si.rounds=3
./gradlew -p commerce experimentTest --tests '*PayoutShareGroupExperimentTest.shareStart' --rerun \
  -Dspring.modulith.test.skip-optimizations=true -Dzb.ss.rounds=5
```
