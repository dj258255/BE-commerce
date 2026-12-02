# ADR-002. Transactional Outbox를 Spring Modulith Event Publication Registry로 구현한다

- 상태: 채택 (Accepted)
- 날짜: 2026-07-05
- 관련: [ADR-001](ADR-001-architecture-spring-modulith.md), [docs/03-아키텍처-설계.md](../03-아키텍처-설계.md) §2

## 맥락

- 결제 완료 이벤트를 다른 모듈(원장·정산)이나 외부(Kafka)로 전달할 때 "DB 커밋"과 "이벤트 발행"이 둘 다 성공해야 함
- 둘을 순진하게 나눠 쓰면(dual write) 두 가지 문제가 생김
  → DB 커밋 후 발행 실패: 이벤트 유실(결제는 됐는데 원장에 안 남음)
  → 발행 후 DB 롤백: 유령 이벤트(원장에는 있는데 결제가 없음)
- 정석 해법은 Transactional Outbox
  → 도메인 변경과 이벤트를 하나의 로컬 트랜잭션으로 저장
  → 릴레이가 나중에 발행

## 선택지

- Outbox 직접 구현: 폴링 릴레이·중복 발행 처리·재시도를 직접 짜야 해 버그 위험이 큼
- Spring Modulith의 Event Publication Registry: 검증된 구현이 있어 채택

## 결정

Outbox를 직접 구현하지 않고 Spring Modulith의 Event Publication Registry를 씀

- 모듈이 `ApplicationEventPublisher`로 이벤트를 발행하면 Modulith가 같은 트랜잭션에서 `event_publication` 테이블에 INSERT
- 트랜잭션 커밋 후 리스너(`@ApplicationModuleListener`)가 호출되고 성공하면 발행 완료로 마킹
- 리스너 실패나 앱 다운 시 미완료 이벤트가 테이블에 남음
  → `republish-outstanding-events-on-restart: true`로 재기동 시 재발행
- `event_publication` 테이블이 곧 outbox
  → 09 문서에서 설계한 `outbox_events` 테이블의 역할을 프레임워크가 검증된 형태로 제공

## 근거

1. 바퀴를 다시 발명하지 않음
   → 폴링 릴레이·중복 발행 처리·재시도를 직접 짜면 버그가 나기 쉬움
   → Modulith 구현은 검증되어 있음
2. at-least-once
   → 트랜잭션이 커밋되면 이벤트는 반드시(언젠가) 발행됨
   → 소비자는 멱등 컨슈머(processed_events, ADR 후속)로 설계
   → (→ 2026-10-04 현행화 ②: 리스너가 계속 실패하는 발행(독약)은 영원히 완료되지 않음. 아래 "현행화" 절 참고)
3. `@ApplicationModuleListener`가 `@Async`와 `@TransactionalEventListener(AFTER_COMMIT)`와 트랜잭션 전파를 한 번에 제공

## 대가

- 외부 Kafka 발행은 Modulith 이벤트를 브릿지로 다시 내보내야 함(`spring-modulith-events-kafka`)
  → Phase 3에서 도입
- 이벤트 페이로드는 Zero-Payload 지향(식별자, 행위, 시각)
  → 순서 역전과 스키마 결합 문제를 피한다고 봄(배민 사례)
  → (→ 2026-10-04 현행화 ③: 스키마 결합은 실재함. 아래 "현행화" 절 참고)
- 직접 구현한 outbox가 아니므로 "검증된 구현을 쓰되 원리는 이해한다"는 판단을 남김
  → 원리는 03 문서에 정리

## 운영에서 드러난 것 (2026-08 실측 후 보강)

"바퀴를 다시 발명하지 않는다"의 대가를 실측에서 치름
검증된 구현의 기본값이 우리 부하 특성에 맞는다고 볼 수는 없음
다계정 부하 실험 중 회차마다 결과가 달라져 원인을 쫓다 두 가지가 나옴(성능 리포트 10절)

① 기본값이 안전하지 않았음
- Modulith의 `completion-mode` 기본값은 `update`
  → 완료 행이 `completion_date`만 채워진 채 남음
- 이 프로젝트에는 `OutboxCleanupScheduler`가 이미 있었음
  → 기본값이 off(`APP_OUTBOX_CLEANUP_ENABLED=false`)
  → 켜지 않은 모든 환경에서 행이 무한히 자람
- 부하 실험 6회에 150,372행이 됨
- 정리 로직은 있었으나 켜야만 안전한 구조였음

② Modulith가 만드는 스키마에는 PK 외 인덱스가 없음
- 리스너 완료마다 도는 `where serialized_event = ? and listener_id = ?` 갱신이 전부 풀스캔
  → `EXPLAIN`: `type=ALL`, `rows=150372`
- `PaymentConfirmedEvent`에는 리스너가 6개
  → 결제 한 건당 6회 실행

둘이 겹친 결과
- 결제 지연이 그동안 처리한 이벤트 누적량에 비례해 나빠짐(현재 부하와는 무관)
- 부하가 일정해도 시간이 갈수록 느려짐
- 원인이 결제 코드 어디에도 없어서 찾기 어려움
- 운영이었다면 서서히, 되돌리기 어렵게 나빠졌을 것

조치: `V24__event_publication_archive_and_index.sql`과 `completion-mode: archive`
- 아카이브 모드에서는 핫 테이블에 아직 처리 안 된 것만 남음
  → 크기 상한이 구조에서 나옴(운영 플래그에 기대지 않음)
- 기존 스케줄러는 그대로 짝을 이룸
  → `CompletedEventPublications`가 `completion-mode`에 따라 대상 테이블을 바꿈
  → 스케줄러는 이제 아카이브를 보존기간 뒤에 비움
- `delete` 대신 `archive`를 고른 이유
  → "무엇이 언제 발행됐는가"가 결제 시스템에서는 감사 자료
- 인덱스는 아카이브가 있어도 넣음
  → 아카이브만 하면 평시엔 빠름
  → 장애로 미완료가 쌓인 순간 다시 풀스캔으로 돌아감
  → 하필 가장 급할 때

남기는 판단
- 라이브러리를 고른 결정 자체는 유지
  → 직접 짰다면 이 두 문제를 포함해 더 많이 틀렸을 것
- "검증된 구현이니 스키마와 기본값은 안 봐도 된다"는 생각은 틀렸음
- 외부 구현이 만드는 테이블도 우리 테이블이고 우리 부하로 커짐

## 현행화 (2026-10-04)

① 상시 재제출 스케줄러가 생김
- 위 "결정"은 미완료 재발행을 `republish-outstanding-events-on-restart`(재기동 시)로만 적었음
- 이제 앱이 떠 있는 동안 주기적으로 재제출하는 `OutboxResubmitScheduler`(`app.outbox.resubmit.enabled`, 기본 off)가 있음
  → `min-age`·틱당 상한(`max-per-tick`)·재제출 쿨다운으로 비용과 선두 막힘을 묶음

② "커밋되면 반드시(언젠가) 발행"에 단서가 붙음
- 리스너가 계속 실패하는 발행(독약)은 영원히 완료되지 않음
- 포기(dead-letter) 장치는 없음
  → 재제출은 계속 시도할 뿐
- 그 상태를 드러내는 것은 `outbox.pending.oldest.age`(정체)와 `outbox.resubmitted`(재제출 지속) 알림

③ "Zero-Payload라 순서 역전·스키마 결합을 피한다"는 틀렸음
- 실제 인프로세스 소비자들은 페이로드의 금액을 그대로 신뢰해 씀
  → 원장 분개 금액, 정산 `settleableBalance`, 에스크로 보류 금액이 모두 이벤트의 값을 그대로 사용
- 이벤트 수신 후 조회로 재확인하는 소비자는 웹훅과 FDS뿐
- 스키마 결합은 실재함
  → 호환성 규칙은 [ADR-026](ADR-026-event-schema-evolution.md)이 담당

④ 알림의 DLQ 격리를 걷어냄(2026-10-04)
- `NotificationService`는 소비 이력을 발송보다 먼저 같은 트랜잭션에 적는 순서로 바뀜
- "완료 마킹 + DLQ"가 공존하는 모순 때문에 발송 실패는 예외로 롤백하고 재전달로 처리
- `DeadLetter` 인프라는 남아 있으나 이 경로에서는 더 이상 적재되지 않음
