# 공유 그룹 첫 시험 두 번 (2026-12-09 09:57)

## 1. 복제 수 기본값(3)으로 실행: 30건 전부 누락
- 소비자 로그: Subscribed → JOINING → RECONCILING → STABLE, 예외 없음, PROC 0줄
- 같은 이미지를 단독으로 띄워 비교한 브로커 로그:
  WARN Auto topic creation failed for __share_group_state with error 'INVALID_REPLICATION_FACTOR': ... target replication factor of 3 cannot be reached because only 1 broker(s) are registered
- share.coordinator.state.topic.replication.factor=1 로 낮추자 콘솔 공유 소비자가 바로 받음
- 테스트의 누락 0 단언이 잡았음. 단언이 없으면 0건이 결과처럼 보였을 것

## 2. 파티션 2 · 소비자 2, S7, 멈춤 8s > 잠금 6s, 호출 뒤
| S7 | 8000 | 6000 | AFTER_CALL | 3/3 | 3 | 재배달 3 | 늦은 확인 거절 3 | 이중 지급 0 | 누락 0 | 펜싱 0 | 조회 0 | 인수 0 | 물결 완료 [10239, 8128, 8089] |
- 다시 받은 소비자는 세 건 모두 좀비 자신(같은 로그에 deliveryCount=1 → ACKFAIL InvalidRecordStateException → deliveryCount=2)
- 소비자 수가 파티션 수보다 많지 않아 파티션마다 주인이 하나 → 잠금이 끝나도 가져갈 다른 소비자가 없음
- 그래서 본 측정의 좀비 칸은 파티션 1 · 소비자 2로 바꿈

### 좀비 레코드 로그 줄
    153:PROC sg-S7-8000-6000-after-call-0-p1 part=1 off=1 deliveryCount=1
    154:ACKFAIL sg-S7-8000-6000-after-call-0-p1 InvalidRecordStateException The record state is invalid. The acknowledgement of delivery could not be completed.
    155:PROC sg-S7-8000-6000-after-call-0-p1 part=1 off=1 deliveryCount=2
    158:PROC sg-S7-8000-6000-after-call-0-p11 part=1 off=4 deliveryCount=1
    159:ACKFAIL sg-S7-8000-6000-after-call-0-p11 InvalidRecordStateException The record state is invalid. The acknowledgement of delivery could not be completed.
    160:PROC sg-S7-8000-6000-after-call-0-p11 part=1 off=4 deliveryCount=2
    165:PROC sg-S7-8000-6000-after-call-0-p21 part=0 off=13 deliveryCount=1
    166:ACKFAIL sg-S7-8000-6000-after-call-0-p21 InvalidRecordStateException The record state is invalid. The acknowledgement of delivery could not be completed.
    167:PROC sg-S7-8000-6000-after-call-0-p21 part=0 off=13 deliveryCount=2

## 3. 파티션 1 · 소비자 2, S7, 멈춤 8s > 잠금 6s, 호출 뒤 (시각을 찍은 실행)

| S7 | 8000 | 6000 | AFTER_CALL | 3/3 | 3 | 재배달 3 | 늦은 확인 거절 0 | 이중 지급 0 | 누락 0 | 펜싱 0 | 조회 3 | 인수 3 | 물결 완료 [2163, 169, 161] |

첫 레코드 처리 시각 기준(ms)

    0      A PROC p1 deliveryCount=1          (지급 뒤 얼림)
    5986   B PROC p1 deliveryCount=2          (잠금 6s 만료 뒤 B 가 다시 받음)
           B TOOK p1 from=A:1 to=B:2          (DB 토큰 2로 인수, 조회로 이미 지급 확인)
    6003   B ACKRES p1 partitions=1 errors=0
    8067   A ACKRES p1 partitions=1 errors=0  (깨어난 좀비의 늦은 확인, 오류 없음)
    12102  A PROC p11 deliveryCount=1
    18101  B PROC p11 deliveryCount=2 / TOOK from=A:1 to=B:2 / 18116 ACKRES errors=0
    20136  A ACKRES p11 errors=0
    24146  A PROC p21 deliveryCount=1
    30144  B PROC p21 deliveryCount=2 / TOOK from=A:1 to=B:2 / 30158 ACKRES errors=0
    32188  A ACKRES p21 errors=0

## 늦은 확인이 거절되기도 하고 조용히 넘어가기도 하는 이유(브로커 소스 4.4.0)

`kafka/server/share/SharePartition.java` `acknowledgeBatchRecords`

    // If startOffset has moved ahead of the in-flight batch, skip the batch.
    if (inFlightBatch.lastOffset() < startOffset) {
        log.trace("All offsets in the inflight batch {} are already archived: {}-{}", ...);
        continue;
    }

- 후임이 확인을 끝내 공유 파티션 시작 오프셋이 레코드를 지나가면 늦은 확인은 오류 없이 건너뜀(2번 시험에 해당하지 않음, 3번 시험)
- 아직 진행 중인 레코드면 소유자 검사(`Member is not the owner ...`)나 상태 검사(`The record state is invalid ...`)로 거절(2번 시험)
- 그래서 늦은 확인 거절은 좀비를 알아채는 신호로 쓸 수 없음
