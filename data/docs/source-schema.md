# 원본 스키마의 출처

- 원본 MySQL 스키마(`compose/init/mysql/01_schema.sql`)는 결제 쪽 `commerce/src/main/resources/db/migration` V1~V72를 따라가며, 데이터 쪽이 읽는 표 9개를 최종 모양으로 합친 것이다.
- 열 이름, 타입, 상태 값, 유일 제약, 외래 키, 인덱스는 원본과 같다.

- 처음 만들 때는 별도 저장소에서 커밋 `ed3757d`(2026-10-06)를 기준으로 삼았다.
- 그 커밋은 지금 main 이력에 없다.
- 그래서 고정 커밋 대신 `commerce/src/test/java/com/beomsu/becommerce/DataSchemaContractMySqlTest.java`가 PR마다 사본을 실제 마이그레이션 전체와 열 단위(이름 · 타입 · NULL 허용)로 대조한다.
- 원본에만 있는 열은 아래 "뺀 열" 표와 테스트의 `OMITTED`에 함께 적혀 있어야 통과한다.
- 2026-11-27 첫 대조에서 문서에 "등"으로만 적혀 있던 `products` 열 넷과 목록에서 빠진 `settlements.payout_reconciled_at`이 걸려 이름으로 적었다.
- V83 · V85가 `settlement_items`에 회수 기준 잔액과 플랫폼 부담분 열을, V84가 `products` · `orders` · `order_items`에 판매자와 쿠폰 스냅샷 열을 더했고 사본도 같이 바꿨다.

## 가져온 표

| 표 | 행 하나의 뜻 | 원본에서 바뀐 마이그레이션 |
|---|---|---|
| `sellers` | 정산을 받는 판매자 | V36, V39, V49(id 1 플랫폼 직판) |
| `products` | 상품 | V1, V53, V84 |
| `orders` | 주문 | V1, V84 |
| `order_items` | 주문 안의 상품 한 줄 | V1, V84 |
| `payments` | 결제 한 건 | V1, V19, V32, V46, V67 |
| `payment_history` | 결제 상태 전이 한 번 | V1 |
| `internal_records` | 승인(seq 0) 또는 취소(seq 1..N) 한 번 | V1, V21, V25 |
| `settlement_items` | 정산 대상 결제 한 건 | V1, V9, V27, V28, V37, V49, V72, V83, V85 |
| `settlements` | 판매자·통화·날짜별 정산 | V1, V11, V30, V37, V40, V49, V52, V65 |

## 뺀 열

| 표 | 뺀 열 | 이유 |
|---|---|---|
| `sellers` | `representative_name`, `payout_account`, `representative_birth_date` | 개인정보. 데이터 실험에 쓰지 않음 |
| `products` | `description`, `image_url`, `featured`, `subcategory_code`(V56), `product_type` · `colour_code` · `colour_name`(V57) | 화면과 검색 필터용. 집계에 쓰지 않음 |
| `payments` | `card_fingerprint`, `recovery_attempts`, `recovery_next_at` | 사기 탐지와 복구 배치의 내부 상태 |
| `settlements` | `payout_hold_reason`, `payout_instruction_reference`, `payout_reconciled_at`, `payout_reconciliation_*`, `payout_report_*`(V65) | 지급 대사. 이 프로젝트 범위 밖 |

## 가져오지 않은 표

- 결제 대행사 웹훅, 멱등 키, 이벤트 발행 기록, 원장(`ledger_*`), 쿠폰·포인트·지갑, 분쟁, 개인화 관련 표는 가져오지 않았다.
- 정산 조정(`settlement_adjustments`)은 6장 이후 필요해지면 추가한다.

## 부하 생성기가 흉내 내는 것과 아닌 것

- `loadgen/loadgen.py`는 상태 값과 전이 순서(주문 생성 → 결제 진행 → 승인 또는 `UNKNOWN` → 복구 배치 확정, 부분 취소, 구매 확정)를 원본과 같게 쓴다.
- 재고 차감, 쿠폰, 수수료 계산, 정산 생성(`settlements`)은 하지 않는다.
- 판매자는 정산 항목을 만들 때 고른다.
- 원본에서 판매자가 정해지는 규칙과 다를 수 있다.
