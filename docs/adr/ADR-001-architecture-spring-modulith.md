# ADR-001. 아키텍처로 Spring Modulith를 채택한다

- 상태: 채택 (Accepted)
- 날짜: 2026-07-05

## 맥락

- 결제 시스템의 도메인은 주문·결제·원장·정산·대사로 뚜렷하게 나뉨
- 처음부터 물리적 MSA(서비스별 배포·DB·네트워크)를 도입하면 두 가지가 생김
  → 분산 트랜잭션·네트워크 장애 같은 인프라 복잡도에 시간을 다 쓰게 됨
  → 보여줘야 할 도메인 설계(멱등성·상태머신·원장·대사)가 묻힘
- 단일 패키지 모놀리스로 만들면 모듈 경계가 흐려짐
  → 결제와 정산이 서로의 내부를 직접 호출하는 스파게티로 가기 쉬움

## 선택지

- 물리적 MSA: 위 맥락의 이유로 기각
  → 멀티 PG 라우팅(확장 08 문서)에서 PG 어댑터를 별도 관점으로 다뤄 MSA 감각은 따로 증명
- 단일 패키지 모놀리스: 경계를 강제할 수 없어 기각
- Spring Modulith 기반 모듈형 모놀리스: 채택

## 결정

Spring Modulith 기반의 모듈형 모놀리스로 개발함

- `com.beomsu.becommerce` 바로 아래 각 패키지가 하나의 애플리케이션 모듈 (order, payment, ledger, settlement, reconciliation, shared)
- 모듈 간 통신은 도메인 이벤트로만 함. 직접 호출 금지
- `package-info.java`의 `allowedDependencies`로 허용 의존을 선언함
  → `ModularityTests.verify()`가 위반 시 빌드를 깨뜨림
  → 아키텍처 규칙을 테스트로 강제
- `shared`만 OPEN 모듈로 두어 공유 값 타입(Money 등)을 자유롭게 참조하게 함

## 근거

1. 경계는 지키고 인프라는 단순하게 유지
   → 모듈 규칙은 정적 검증으로 강제하고 배포는 단일 아티팩트라 운영이 단순
   → 나중에 특정 모듈을 물리적으로 떼어낼 때 이미 이벤트로 소통하므로 전환 비용이 낮음
2. 핵심 이점은 Event Publication Registry가 곧 Transactional Outbox라는 점
   → [ADR-002](ADR-002-outbox-event-publication-registry.md) 참조
3. 문서 자동 생성
   → 모듈 다이어그램(PlantUML)이 테스트에서 생성되어 아키텍처가 코드와 항상 동기화됨

## 대가

- 독립 배포와 독립 스케일링 불가
  → 이 규모에서는 필요 없음
- 모듈 간 이벤트 통신이 직접 호출보다 추적하기 어려움
  → Spring Modulith의 이벤트 로깅과 관측성(Phase 6)으로 보완
