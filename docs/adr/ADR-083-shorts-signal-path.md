# ADR-083. 숏폼 시청 신호는 media 자신의 표에 남긴다: 커머스의 개인화 Kafka/CDC 경로를 재사용하지 않는다

- 상태: **채택**
- 날짜: 2026-10-08
- 관련: `ShortViewEvent`, `ShortsViewSignalService`, `ShortsFeedRanker`, `V79__short_view_events.sql`,
  [ADR-043](ADR-043-home-impression-log.md), [ADR-047](ADR-047-cdc-for-activity-not-outbox.md),
  [ADR-080](ADR-080-media-gradle-submodule.md), [docs/shorts-feed-ranking.md](../shorts-feed-ranking.md)

## 맥락

- R27 요구: /shorts 화면의 시청 신호를 기록하고, 기존 개인화 파이프라인이 읽을 수 있는 경로로 발행
- 저장소에 이미 있는 개인화 이벤트 경로
  → `com.beomsu.becommerce.personalization`(commerce) 모듈의 `UserActivity`
  → `user_activities` 테이블
  → (설정에 따라) Kafka 토픽 `user.activity`
  → `KafkaContextTransport`
- 먼저 이 경로를 그대로 쓸 수 있는지 읽었다

## 선택지

| 대안 | 버린 이유 |
| --- | --- |
| `user_activities`에 `activityType`을 늘려 그대로 사용 | `source`가 `SYNTHETIC`로 하드코딩돼 실데이터를 구분할 길이 없음 |
| | 그 표는 "E1의 이벤트 원천이자 E2가 재생할 합성 로그"라서, 섞으면 온라인 컨텍스트 신선도 측정 실험이 오염됨 |
| `PersonalizationController`에 엔드포인트 추가 | 인가가 `ROLE_USER`라 비로그인을 포기해야 함 |
| | media가 commerce 내부 모듈에 쓰기 의존을 갖게 되어 R32(media와 commerce의 경계)를 되돌림 |
| Outbox(Spring Modulith Event Publication Registry)로 발행 | 시청 신호는 관측 데이터(도메인 상태 아님) |
| | ADR-043이 같은 판단을 이미 내렸음(발행량에 비례해 자라는 구조를 관측에 쓰지 않음) |
| Kafka로 직접 발행 | 브로커 없는 기본 실행에서 기록이 사라짐(ADR-043과 같은 이유) |

## 결정

- 기존 경로를 재사용하지 않음
- ADR-043(홈 노출 로그)의 선례를 media 모듈 자신의 표 `short_view_events`로 따름
  → 요청(시청 세션) 단위 한 행
  → Outbox와 Kafka에 태우지 않음
  → 기록 실패가 화면을 막지 않음
- R28의 점수 계산(완료율, 상품 선호 일치)은 media 안에서 이 표를 직접 읽음
  → commerce의 개인화 모듈을 거치지 않음

### 기존 경로를 못 쓰는 근거 3가지

1. 합성 데이터 전용으로 고정돼 있음
   - `UserActivity` javadoc: "실제 사용자 행동이 아니라 부하 생성기가 흘린 것"
   - 저장되는 모든 행의 `source`는 상수 `UserActivity.SOURCE_SYNTHETIC`로 하드코딩
   - 실데이터를 넣을 입력 지점이 없음
2. 쓰기 엔드포인트가 실제 화면용 표면으로 문서화돼 있지 않음
   - `PersonalizationController.record`(`POST /api/v1/personalization/activity`) javadoc: "합성 생성기용이다 — 실제 화면이 부르는 표면이 아니다."
   - `hasRole("USER")`로 잠겨 있어 R27이 요구하는 비로그인 익명 식별자 시청을 담을 수 없음
   - 허용 활동 유형이 `CLICK`, `VIEW` 둘뿐이라 시청시간, 완료, 다시보기, 건너뛰기, 상품탭을 표현할 수 없음
3. 파이썬 쪽 `personalization/`도 이 신호를 읽는 자리가 아님
   - H&M과 Amazon_Fashion 공개 데이터셋을 쓰는 오프라인 학습, 실험 파이프라인
   - `personalization/docs/01-architecture.md` §6: "실사용자가 없다"
   - 숏폼의 실시간 시청 신호를 소비하는 코드가 없음

해석
- "기존 개인화 파이프라인이 읽을 수 있는 경로"는 커머스 쪽 Kafka/CDC 경로로 읽지 않음
- 이 저장소가 관측 데이터에 실제로 적용해 온 패턴(ADR-043)으로 읽는 편이 정확해 그 패턴을 따름

## 대가

- "개인화 파이프라인"의 두 의미가 저장소 안에 공존
  → commerce의 실험용 컨텍스트 파이프라인(합성)과 media의 관측, 랭킹(R28)은 표와 목적이 다름
  → 나중에 숏폼도 홈처럼 실사용자 컨텍스트에 반영하려면 `user_activities`의 `source`를 실데이터용으로 분리하는 설계가 먼저 필요함(지금은 범위 밖)
- 표가 자람
  → ADR-043의 `home_impressions`와 같은 문제
  → 보존 정책(배치 삭제)을 아직 붙이지 않음
  → 쓰임이 생기기 전이라 재지 않았고, ADR-043과 같은 판단이며 다시 볼 조건에 남김
- 상품 선호 일치 신호가 자기 자신의 과거 완료 기록을 포함
  → 지금 보는 영상을 과거에 완료한 적이 있으면 선호 집합에 들어가 약간의 자기강화가 생김
  → 영향은 작음(상품 겹침 비율 하나이고 가중치 0.2)
  → 문제가 커지면 지금 후보를 선호 집합 계산에서 뺌
