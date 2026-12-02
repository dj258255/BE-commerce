# ADR-085. 방송 중 "바로 주문"은 Redis 선점(TTL) 게이트 + 기존 commerce 주문·결제 흐름 재사용으로 만든다

- 상태: **채택**
- 날짜: 2026-10-09
- 관련: R10~R14(R15는 다음 단계), R32,
  [42-라이브커머스-숏폼-명세.md](../42-라이브커머스-숏폼-명세.md) §5,
  [ADR-003](ADR-003-stock-deduction-timing.md)(재고 차감 시점),
  [ADR-004](ADR-004-stock-deduction-locking.md)(재고 차감 락),
  [ADR-039](ADR-039-constraint-source-real-stock.md)(실 재고를 원천으로),
  [ADR-018](ADR-018-module-internal-packages.md)(모듈 내부 패키지),
  [ADR-080](ADR-080-media-gradle-submodule.md)(media Gradle 서브모듈),
  [ADR-084](ADR-084-live-pin-sync-via-program-date-time.md)(R8·R9 고정)

## 요약

지금 유효한 결정

- 방송 한정 수량 N은 media의 `LiveOrderGate`가 Redis ZSET으로 지킨다.
- 카탈로그 재고는 commerce가 지킨다.
- 둘 다 통과해야 주문이 만들어진다.
- Redis 키는 `live:pin:{broadcastId}:{generation}:holds`.
- `LivePin.generation`은 `pin()`을 부를 때만 올린다(경과 2026-10-09 수정).
- 멤버 키는 멱등 키.
- Lua 스크립트는 키에 `PEXPIRE`를 걸지 않고 스스로 치우지도 않는다(경과 결정 7).
- 선점 TTL 기본값은 5분(`app.live.order.hold-ttl`).
- Redis 장애 시에는 fail-closed로 거절한다.
- 주문은 새 테이블 없이 `CheckoutService.createSpecialPriceOrder`로 만든다.
- 멱등은 `SpecialPriceOrderPlacement`로 감싼 `IdempotencyService`를 재사용한다.
- commerce 확정이 실패하면 슬롯을 즉시 release하고 예외를 그대로 올린다.
- `recordOrder`만 실패하면 release하지 않고 주문 결과를 돌려준다(경과 어긋남 2).
- `LiveOrderHoldReconciler`가 기본 5초 폴링(`app.live.order.hold-recovery.interval-ms`)으로 처리한다.
  - PAID는 영구화
  - IN_PROGRESS는 유지
  - OTHER는 반환(경과 결정 7)
- `QUANTITY_CHANGED`는 R9의 `effectiveAt`과 `seq` 게이트를 둘 다 건너뛰고 즉시 방송한다(경과 결정 8).

대가

- Redis가 완전히 죽으면 그 방송의 "바로 주문"이 전부 거절된다.
- `recordOrder`가 실패한 홀드는 조정자가 기록 없음으로 보고 반환한다. 슬롯이 다른 사람에게 넘어갈 수 있다.

다시 볼 조건

- 사용자당 한정이 필요해지면 ZSET 멤버를 `userId`로 바꾸는 규칙을 더한다.
- 더 빠른 반영이 필요해지면 폴링 대신 `PaymentRecoveredEvent` 같은 기존 결제 이벤트를 구독한다.
- Redis 이중화와 Sentinel 구성은 범위 밖.

기각한 것

- 클라이언트가 수량을 보내는 안: 가중합을 Lua로 다시 짜야 해서 수량 1로 고정
- 방송 한도를 MySQL `stock_reservations`에 두는 안: 방송 차원이 없어 Redis 사용
- media에 자체 멱등 테이블을 만드는 안: R32가 금지하는 주문 로직 중복이라 기각

## 맥락

R10~R12는 고정 상품 카드의 "바로 주문"을 다룬다. 제약은 셋이다.

- R10: 가능 여부와 금액은 서버의 고정 상태(`LivePin`)로 판정한다. 클라이언트가 보낸 값은 쓰지 않는다.
- R11: 장바구니를 거치지 않는다.
  - 주문 생성·결제는 기존 commerce 흐름을 그대로 호출한다.
  - media에는 주문·결제·재고 확정 로직을 두지 않는다(R32).
- R12: 방송 특가 한정 수량 N에 동시 주문이 몰려도 확정 주문 수량 합이 N을 넘지 않는다.
  - 같은 멱등 키로 다시 와도 주문이 두 번 생기지 않는다.

ADR-003·ADR-004가 카탈로그 재고(`stock` 테이블, 상품당 하나)를 이미 지킨다.

- 조건부 UPDATE로 원자적 차감(ADR-004)
- 승인 시점 차감, 한정 상품은 `AT_PAYMENT`로 선점(ADR-003)

R12의 한도는 그것과 다른 대상이다.

- "이 방송에서 이 상품에 건 한정 수량 N"은 판매자가 방송마다 정하는 프로모션 한도다.
- 카탈로그 재고가 10,000개여도 방송 특가는 50개로 제한할 수 있다.
- 명세 5절이 둘을 분리해 적은 이유다: "방송-상품 한도를 Redis에서 선점(TTL) → 기존 MySQL 재고 차감으로 확정."

## 결정 1: 두 한도를 분리하고 둘 다 지킨다

| 한도 | 저장소 | 지키는 쪽 | 바뀌는 곳 |
|---|---|---|---|
| 방송-상품 한정 수량 N | Redis ZSET(`live:pin:{broadcastId}:holds`) | media(`LiveOrderGate`, 새로 만듦) | 이 ADR |
| 카탈로그 재고 | MySQL `stock` | commerce(`StockReservationService`/`StockDeductionService`) | 손대지 않음 |

- `LiveOrderService.order(...)`는 Redis 게이트를 통과한 요청만 commerce 주문 생성으로 넘긴다.
- commerce 쪽은 평소와 같이 `CheckoutService`의 재고 전략(`CHECK`/`AT_ORDER`/...)을 탄다(결정 3).
- 두 레이어를 독립적으로 통과해야 주문이 만들어진다(defense in depth).
- Redis 게이트에 버그가 있어도 카탈로그 재고가 없으면 거절된다.

## 결정 2: Redis 선점은 Lua 스크립트 ZSET, 멤버 키는 멱등 키, 실패 시 fail-closed

이 코드는 R13·R14까지 반영한 지금의 최종 모습이다.

- 처음에는 score가 지나면 스크립트가 스스로 `ZREMRANGEBYSCORE`로 치웠다.
- `ZADD` 뒤에 `PEXPIRE`로 키 자체에도 TTL을 걸었다.
- 둘 다 R13 작업 중에 없앴다.
- 경위와 실제 사고(PAID 홀드가 키 TTL로 함께 지워짐)는 "결정 7"과 "어긋남 1"에 있다.

```lua
-- KEYS[1] = live:pin:{broadcastId}:{generation}:holds
-- ARGV = [member(=멱등 키), now_ms, ttl_ms, limit]
local member = ARGV[1]
local now = tonumber(ARGV[2])
local expireAt = now + tonumber(ARGV[3])
if redis.call('ZSCORE', KEYS[1], member) then           -- 같은 멱등 키 재시도
  redis.call('ZADD', KEYS[1], expireAt, member)          -- TTL(= "만료 평가 후보가 되는 시각")만 늘리고 성공
  return 1
end
if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[4]) then
  return 0                                               -- 매진
end
redis.call('ZADD', KEYS[1], expireAt, member)
return 1
```

멤버 키를 멱등 키 그대로 쓴 이유(R12.2)

- 같은 멱등 키로 재시도가 오면 "이미 멤버인가"를 먼저 본다.
- 멤버면 TTL만 늘리므로 슬롯을 두 번 쓰지 않는다.
- Redis 게이트 자체가 멱등하다.
- 뒤에 오는 commerce의 멱등 처리(결정 4)와 같은 키로 독립적으로 멱등을 보장한다.
- 한쪽이 없어도 다른 쪽이 중복 생성을 막는 이중 안전장치다.

score의 의미(R13 이후)

- 값은 "만료 평가 후보가 되는 시각"이다(삭제 시각이 아님).
- 스크립트는 스스로 치우지 않는다.
- 선점 중인 인원(`ZCARD`)은 실제로 반환되기 전까지 유지된다. 과소판매 쪽 안전장치이고 fail-closed와 같은 방향이다.
- 지난 score를 평가해 반환하거나 영구화하는 일은 `LiveOrderHoldReconciler`(결정 7)만 한다.

TTL 기본값 5분

- 명세의 가정("수량 선점 TTL 기본값은 5분이며 결제 UNKNOWN은 예외로 유지된다")과 맞춘다.
- `app.live.order.hold-ttl`로 바꿀 수 있다.

Redis 장애 시 fail-closed

- `RedisVelocityCounter`(commerce, fail-open)와 의도적으로 반대 방향이다.

| | fail-open(`RedisVelocityCounter`) | fail-closed(`LiveOrderGate`, 이 ADR) |
|---|---|---|
| 상황 | 이상거래 속도 제한 | 한정 수량 선점 |
| 실패 시 | 통과시킨다(1로 집계) | 거절한다(예외를 그대로 던진다) |
| 근거 | 못 세면 통과시켜도 가용성이 이득. 과금·결제를 막지 않는다 | 못 세면 N을 넘길 수 있다. R12의 핵심 불변식(확정 합계 ≤ N)이 가용성보다 우선한다 |

## 결정 3: commerce는 새 엔티티·테이블 없이 "가격 오버라이드 경로"만 더한다

- `OrderItem.of(productId, productName, unitPrice, quantity)`는 원래 카탈로그 조회 없이 명시적 단가를 받을 수 있었다.
- 가격이 카탈로그에 고정돼 있던 곳은 `CheckoutService.createOrder`의 호출부뿐이다.
- 그래서 `CheckoutService`에 새 메서드 하나(`createSpecialPriceOrder(userId, productId, unitPrice)`)만 추가한다.
- 재고 보호·주문 저장 로직(`buildAndSaveOrder`로 추출)은 기존 `createOrder`와 100% 공유한다.
- 수량은 늘 1이다(버린 대안 참고).
- 가격은 호출자(media)가 넘긴 값을 쓴다.
- 상품 실존은 다시 확인한다. 카탈로그에서 사라진 상품으로 주문이 만들어지지 않게 한다.

대기열 게이트와 재고 전략

- 이 메서드는 대기열 게이트(이벤트 상품 전용 선착순)를 타지 않는다. 다른 프로모션 기구이고, 방송 한정 수량은 R12의 Redis 게이트가 본다.
- 재고 전략(`StockReservationService`의 CHECK/AT_ORDER/AT_PAYMENT)은 그대로 적용된다. 방송 특가 주문도 카탈로그 재고를 쓰는 실제 주문이다.

새 MySQL 테이블과 Flyway 마이그레이션은 필요 없다. `LivePin`(ADR-084)과 기존 `orders`/`stock`/`idempotency_records` 테이블로 충분하다.

## 결정 4: 멱등(R12.2)은 기존 `IdempotencyService`를 재사용한다

- `IdempotencyService`는 `order.idempotency` 패키지의 order 모듈 내부 컴포넌트다.
- media가 직접 부를 수 없다(모듈 경계, ADR-018).
- order 모듈이 공개 진입점을 하나 내준다. 읽기 파사드 `ProductCatalogFacts`가 있는 자리에 쓰기 파사드 `SpecialPriceOrderPlacement`(order 루트 패키지)를 더했다.
- 파사드 안(order 모듈 내부는 경계 제약이 없다)에서 `IdempotencyService.execute(key, "/internal/live-order", "POST", {userId, productId, unitPrice}, ..., () -> checkoutService.createSpecialPriceOrder(...))`로 감싼다.
- `/payments/confirm`이 쓰는 것과 같은 primitive다.
- 키는 같은데 productId·unitPrice가 다르면 기존 규칙대로 422(`IDEMPOTENCY_KEY_REUSED`)로 거절된다.

media 쪽에는 멱등 저장소를 새로 두지 않는다.

- Redis 게이트의 "멤버=멱등 키" 재진입 처리(결정 2)는 같은 요청이 같은 슬롯을 두 번 쓰는 것을 막는다.
- "commerce 호출이 이미 성공해 주문이 있다"는 사실은 `IdempotencyService`가 갖고 있다.
- 두 메커니즘이 같은 멱등 키로 독립적으로 중복을 막으므로 한쪽만으로도 R12.2가 유지된다.

### 경계: media(`live.OrderPlacement`)와 commerce(`order.SpecialPriceOrderPlacement`)

```
media(live)                              commerce
──────────────────────                   ──────────────────────────────
LiveOrderService                         (경계: 모듈별 allowedDependencies)
  → LiveOrderGate (Redis, R12)
  → OrderPlacement (포트, media가 정의)  ← LiveOrderPlacementAdapter (구현, commerce 물리 위치)
                                                → order.SpecialPriceOrderPlacement (공개 진입점)
                                                    → IdempotencyService (order 내부)
                                                    → CheckoutService.createSpecialPriceOrder (order 내부)
                                                        → StockReservationService (order 내부, 손대지 않음)
```

- `ProductLookup`/`LiveProductLookupAdapter`(R8)와 같은 모양이다.
  - split package
  - 인터페이스는 media에 정의
  - 구현은 commerce 쪽 같은 패키지 이름 파일
- 새 패턴은 만들지 않았다.

## 결정 5: Redis 선점 뒤 commerce 확정이 실패하면 즉시 release하고 거절을 그대로 올린다

핵심 질문은 "Redis 선점(TTL)과 MySQL 확정의 경계에서 무엇이 어긋날 수 있는가"이다.

어긋남

- `LiveOrderGate.tryReserve`가 슬롯을 내줬다(Redis N 한도 통과).
- 직후 `OrderPlacement.place`(commerce 호출)가 실패한다. 사례:
  - 상품이 그 사이 카탈로그에서 삭제됨(`PRODUCT_NOT_FOUND`)
  - 카탈로그 재고 소진(`OUT_OF_STOCK`). Redis N 한도와 무관하게 실제 재고가 먼저 동난 경우
  - `IdempotencyService`의 키 재사용 불일치 거절(`IDEMPOTENCY_KEY_REUSED`)
  - MySQL 자체 장애

처리

- `LiveOrderService.order`가 `orderPlacement.place(...)`를 `try/catch (RuntimeException)`로 감싼다.
- 어떤 예외든 `gate.release(broadcastId, idempotencyKey)`로 슬롯을 즉시 돌려준다.
- 원래 예외를 그대로 다시 던진다.

결과

- 슬롯이 낭비되지 않는다. 바로 다음 요청이 같은 N 중 하나를 쓴다(TTL 만료를 기다리지 않는다).
- 호출자에게 commerce가 준 실패 사유가 그대로 올라간다(예: `OUT_OF_STOCK` 409). media가 "확정 실패"를 다른 말로 가리지 않는다.
- 같은 멱등 키로 재시도하면 처음부터 다시 실행된다.
  - 해제됐으니 Redis 게이트에 멤버가 없어 다시 선점한다.
  - 그 키로 "성공한" 기록이 없어 `IdempotencyService`도 다시 실행한다(실패한 시도는 레코드를 완료 상태로 남기지 않는다. 기존 규약).
- 확정 안 된 선점이 슬롯만 차지하고 주문이 없는 상태가 남지 않는다.

버린 처리

| 대안 | 버린 이유 |
|---|---|
| 실패해도 슬롯을 그대로 둔다(TTL 만료만 기다림) | 상품 삭제·일시 카탈로그 재고 소진처럼 금방 다시 시도하면 될 실패까지 5분을 묶는다. N이 작을수록(50개) 매진 오판이 생긴다(실제로는 48개만 나갔는데 게이트는 50이 다 찬 것으로 보임) |
| Redis 게이트를 2단계(soft-hold → commerce 성공 후 confirm)로 나눠 성공 전까지 카운트하지 않는다 | 두 요청이 "아직 soft-hold 상태"인 채 동시에 commerce를 호출해 N을 넘기기 쉬워진다. 선점 자체가 카운트에 들어가야 R12의 "확정 합계 ≤ N"이 경합 중에도 성립한다(홀드=즉시 카운트, R12.1의 핵심) |

## 경과

처음 결정 뒤에 이어진 측정과 바뀐 결정을 적은 순서대로 둔다.

### 2026-10-09 수정: 재고정(re-pin) 결함

- 같은 방송에서 다시 고정하면 Redis 홀드 키가 이전 고정분과 섞이는 결함을 고쳤다(옛 "다시 볼 조건"에 적었던 것).
- 재현 테스트를 먼저 쓰고 실패를 확인한 뒤 고쳤다.
  - `LivePin.generation`이 없는 상태에서 `LiveOrderConcurrencyTest`/`LiveOrderConcurrencySandboxTest`에 "완판 → 재고정 → 새 한도만큼 다시 확정돼야 한다" 테스트를 추가하면 실패했다.
  - 이전 드롭의 홀드가 남아 새 드롭이 즉시 매진으로 보였다.
  - 아래 수정으로 통과시켰다.

#### 결정 6: `LivePin`에 `generation`(세대)을 추가하고 Redis 키도 세대로 가른다

- `LivePin.generation`(bigint, 기본 0)은 `pin()`을 부를 때만 올린다.
  - `changePrice()`·`unpin()`은 올리지 않는다.
  - 가격 변경은 같은 드롭의 연장이다. 올리면 가격만 바꿔도 선점 카운트가 리셋돼 한도보다 더 팔 수 있다.
  - `seq`(모든 이벤트에 단조 증가, R9 재생 동기화용)와는 독립된 축이다.
- `LiveOrderGate`의 Redis 키를 `live:pin:{broadcastId}:holds`에서 `live:pin:{broadcastId}:{generation}:holds`로 바꿨다.
  - `tryReserve`/`release`가 `generation`을 추가 인자로 받는다.
  - `LiveOrderService`가 매 호출마다 지금 고정의 `pin.getGeneration()`을 읽어 넘긴다.
  - 호출자가 세대를 따로 기억할 필요가 없다(매번 최신 `LivePin` 행에서 읽는다).
- 마이그레이션 `V81__live_pins_generation.sql`: 기존 행은 0으로 채운다. 이미 고정 중인 방송도 선점 중인 주문이 없는 상태에서 배포되므로 안전하다.

`seq`를 쓰지 않은 이유

- `changePrice()`도 `seq`를 올린다.
- `seq`로 Redis 키를 가르면 가격만 바꿔도 홀드 카운트가 리셋돼 같은 드롭 안에서 한도보다 더 팔 수 있다.
- "가격 변경은 유지, 새 고정은 분리"를 만족하려면 분리된 필드가 필요했다.

검증(실 경로, 2026-10-09, `tools/run-live-order-stock.sh`)

- 한정 5개로 상품 고정 → 15명 동시 주문 → 확정 5 / 거절 10(완판)
- 고정 해제 → 같은 상품을 한정 8개로 재고정(2번째 드롭, `generation` 상승) → 20명 동시 주문 → 확정 8 / 거절 12
- 수정 전이었다면 2차 라운드가 1차의 완판(홀드 5개)을 물려받아 한도 8에 못 미치거나 즉시 매진으로 보였을 것이다.
- 실제로는 8개 전부 새로 확정됐다.
- 스크립트가 `docs/performance/runs/.../round1-curl-output.txt`·`round2-curl-output.txt`에 원본을 남긴다.

#### 버린 대안(수정 시점에 추가로 검토)

| 대안 | 버린 이유 |
|---|---|
| 고정 해제(`unpin`) 시점에 그 세대의 Redis 키를 능동적으로 비운다(`DEL`) | TTL(5분) 안에 재고정이 없으면 어차피 자연 소멸한다. 능동 삭제는 Redis 왕복만 하나 늘린다. 근본 원인(키가 세대로 안 갈린 것)을 고치지 못한다. 재고정이 TTL 안에 빠르게 일어나는 경우(테스트가 재현한 상황)는 여전히 깨진다 |
| `LivePin.id`(JPA 행 식별자)로 범위를 잡는다 | 행이 방송당 하나뿐이라(재사용, `uk_live_pins_broadcast`) `id`는 방송 생애 동안 안 바뀐다. 재고정을 구분하지 못하는 점은 `broadcastId` 단독과 같다 |
| `effectiveAt`(타임스탬프)으로 범위를 잡는다 | 같은 밀리초에 두 이벤트가 겹칠 수 있다(저장 정밀도·동시 호출). `generation`(정수 세대)보다 읽기도 어렵다. 단조 증가 정수 카운터가 더 단순하고 안전하다 |

### 2026-10-09(계속): R13(미결제 반환·UNKNOWN 유지)과 R14(매진 즉시 전환) 구현

#### 결정 7: R13은 폴링 조정자(`LiveOrderHoldReconciler`)가 결제 상태를 읽어 셋으로 가른다

ZSET score의 의미를 "삭제 시각"에서 "만료 평가 후보가 되는 시각"으로 바꿨다.

- 예전(R12 단계)에는 score가 지나면 `tryReserve`가 스스로 `ZREMRANGEBYSCORE`로 치웠다.
- 그러면 결제 결과가 UNKNOWN인 홀드도 TTL이 지나는 순간 조건 없이 사라진다. R13.2("UNKNOWN인 동안은 유지")를 어긴다.
- 그래서 자동 삭제를 없앴다.

조정자의 동작

- `LiveOrderHoldReconciler`(media)를 `@Scheduled`로 주기 실행하는 `LiveOrderHoldRecoveryScheduler`가 호출한다.
- TTL이 지난 후보마다 commerce에 결제 결과를 묻는다.
  - 포트는 `OrderPaymentStatus`다. R10~R12의 `ProductLookup`·`OrderPlacement`와 같은 split-package 패턴이다.
  - 구현은 `LiveOrderPaymentStatusAdapter`가 commerce의 `OrderPaymentStatusFacts`를 감싼다.
- 결과를 셋으로 가른다.
  - PAID → `confirmPermanently`(score를 먼 미래로 보낸다. 다시는 평가 후보가 되지 않는다)
  - IN_PROGRESS(주문 상태 `PAYMENT_IN_PROGRESS`, 기존 체크아웃 사가가 쓰는 "결과 모름" 표현 그대로, ADR-007) → 그대로 둔다(R13.2)
  - OTHER(미결제·실패·취소·만료·기록 없음) → 즉시 반환(R13.1)하고 남은 수량 갱신을 방송

결제 복구는 중복 구현하지 않는다(R32).

- `PaymentRecoveryService`가 PG 조회로 UNKNOWN을 확정하면 주문 상태가 바뀐다.
- 다음 주기(기본 5초, `app.live.order.hold-recovery.interval-ms`)에 조정자가 바뀐 상태를 읽어 PAID/OTHER로 처리한다.
- 폴링으로 엮었다(이벤트 구독 미사용).
  - TTL 기본 5분에 폴링 주기 5초라 지연은 무시할 수준이다.
  - 새 이벤트 타입을 추가해 결제 모듈에 결합을 만들지 않는 쪽을 택했다.

스케줄러는 `app.live.order.hold-recovery.enabled=true`일 때만 켜진다.

- `local`·`worker` 프로파일은 기본 on, API 배포는 기본 off.
- `LiveBroadcastGraceScheduler`와 같은 게이트 관례다.

#### 어긋남 1(재현·수정함): Redis 키 자체에 건 TTL이 영구화된(PAID) 홀드까지 지웠다

- R12 단계의 Lua 스크립트는 멤버를 더할 때마다 `PEXPIRE KEYS[1] ttlMs`로 키 전체에도 TTL을 걸었다.
- 당시에는 "아무도 안 쓰면 치워진다"는 안전장치였다. 활발히 팔리는 동안은 호출마다 갱신돼 문제가 없었다.
- R13은 PAID 홀드를 영구화하려고 멤버가 영원히 `ZCARD`에 남아야 한다.
- 키가 `ttlMs`(기본 5분) 동안 새 호출이 없으면 Redis가 키를 통째로 지운다. PAID로 영구화한 멤버까지 사라진다.
- 판매가 잠시 멈추면 결제까지 끝난 주문의 선점 기록이 사라진다. 남은 수량이 원래 한도로 되돌아가 보인다(집계 유실이며 과소판매는 아님).

재현과 수정

- 재현 테스트를 먼저 만들었다가 실제로 걸렸다.
  - `LiveOrderHoldReconciliationSandboxTest`를 `app.live.order.hold-ttl=300ms`로 짧게 돌렸다.
  - PAID·UNKNOWN 테스트가 전부 `currentCount=0`(키 소멸)으로 실패했다.
- 수정: Lua 스크립트에서 `PEXPIRE` 호출을 전부 없앴다. 키에는 TTL을 걸지 않는다.
- 키가 무한정 자라지 않는다. 멤버 수는 `limit`로 상한이 걸린다(게이트가 그 이상을 못 넣는다).
- "안 쓰면 치운다"가 막으려던 문제(무한정 증가)는 한도 상한으로 이미 해결돼 있었다.

| 대안 | 버린 이유 |
|---|---|
| 키 TTL을 유지하되 훨씬 길게(예: 24시간) 잡는다 | 얼마나 길어야 안전한지 보장이 없다. 방송이 하루 넘게 쉬다 재개되면 똑같이 터진다. 근본 원인(PAID도 지워짐)을 안 고친다 |
| PAID로 영구화할 때마다 키 TTL을 PERSIST(TTL 해제)로 되돌린다 | 매번 Redis 호출이 늘고 그 호출이 실패하면 같은 문제로 돌아간다. TTL을 안 거는 쪽이 더 단순하고 실패 지점이 하나 적다 |

#### 어긋남 2: commerce 주문은 성공했는데 `recordOrder`(선점-주문 연결 기록)가 실패하면

첫 구현의 위험

- `LiveOrderService.order`가 `orderPlacement.place(...)`(commerce 호출)와 `gate.recordOrder(...)`(그 홀드가 어느 주문인지 Redis에 기록)를 같은 try 블록에 두었다.
- 실패하면 둘 다 release했다.
- `place`가 성공한 뒤 `recordOrder`만 실패하면(그 사이 Redis가 한 번 끊기는 경우 등) catch가 이미 만들어진 주문의 선점까지 release한다.
- Redis는 자리가 비었다고 보고 다른 요청에게 슬롯을 다시 내준다. MySQL에는 실제 주문이 이미 있다.
- 한도 N을 넘기는 결과로 이어진다. "Redis는 선점했는데 MySQL 확정이 어긋난다"의 반대 방향 사례다. 이번에는 MySQL이 먼저 확정되고 Redis 쪽 부기가 어긋난다.

처리

- `orderPlacement.place(...)` 호출만 release 대상 try 블록에 남겼다.
- `recordOrder`·방송은 별도의 try 블록으로 분리했다.
- 실패해도 release하지 않고 로그만 남긴다.
- 주문 결과는 고객에게 그대로 돌려준다(주문을 잃지 않는다).
- 테스트: `LiveOrderServiceTest.doesNotReleaseWhenRecordOrderFailsAfterOrderSucceeds`

남는 위험(다시 볼 조건)

- `recordOrder`가 실패한 홀드는 `orderNoOf`가 `null`을 돌려준다.
- TTL이 지나면 조정자가 "기록 없음"을 `OTHER`로 취급해 반환한다.
- 그 사이 고객이 결제를 끝내도(실제 PAID 주문) 슬롯은 이미 다른 사람에게 넘어갈 수 있다.
- 발생 확률은 매우 낮다고 봤다. `tryReserve` 직후의 `recordOrder`만 실패하려면 아주 좁은 시간창에 Redis가 끊겨야 한다.
- 고치려면 "멱등 키로 commerce의 주문 생성 기록을 다시 조회"하는 보조 경로가 필요하다. 새 조회 포트를 하나 더 만드는 일이라 비용 대비 효과가 낮다고 판단해 안전장치를 더 쌓지 않았다.

#### 결정 8: R14는 `QUANTITY_CHANGED`가 R9의 `effectiveAt`·`seq` 게이트를 둘 다 건너뛴다

- `LiveOrderService.order`가 주문을 확정할 때마다, 그리고 조정자가 반환할 때마다 지금 `gate.currentCount`로 남은 수량을 다시 구한다.
- `QUANTITY_CHANGED` 이벤트를 즉시 방송한다(`LivePinEventType.QUANTITY_CHANGED`, PINNED·PRICE_CHANGED와 별도 타입).
- R9는 가격·고정 변경을 "영상 재생 시점(`effectiveAt`)에 도달한 뒤에만" 보여 준다. R14는 "1초 안에"를 요구한다.
- 매진인데 주문 가능한 것처럼 몇 초 더 보이면 결제 실패·CS 비용이 생긴다.
- 가능 여부(안전 문제)가 가격 표시 정합성(영상과 안 맞아 보이는 문제)보다 우선한다고 판단했다.
- 클라이언트(`apps/web/lib/livePin.ts`)는 이 타입만 `pending`에 쌓지 않고 받는 즉시 카드에 병합한다.
  - `applyQuantityChanged`가 `remainingQuantity`만 바꾼다.
  - 상품 이름·가격은 건드리지 않는다(이 이벤트에는 그 필드가 없다).

실제로 걸린 문제와 수정(클라이언트)

- 서버는 `QUANTITY_CHANGED`에 `pin.getSeq()`를 그대로 싣는다. 가격 변경처럼 "드롭이 바뀌는" 이벤트는 아니므로 seq를 올리지 않는다.
- 같은 드롭 안의 모든 수량 갱신(주문 10건이면 10개 메시지)이 같은 seq 값을 공유한다.
- R9.3의 "seq가 이미 적용한 값보다 작거나 같으면 무시"를 이 타입에도 적용하면 문제가 생긴다.
  - 첫 수량 갱신을 적용한 순간 `lastAppliedSeq`가 그 값으로 고정된다.
  - 이후 모든 수량 갱신(매진 포함)이 "이미 처리한 seq"로 걸러진다.
  - 화면이 첫 주문 이후 다시는 안 바뀐다.
- 그래서 `receiveLivePinEvent`는 `QUANTITY_CHANGED`에 seq 검사를 하지 않는다.
  - WebSocket은 같은 연결에서 순서를 보장하므로(TCP) 전송 순서는 보통 맞다.
  - 재연결 경합으로 아주 드물게 흐트러져도 다음 수량 갱신이나 재연결 스냅샷이 고친다(다시 볼 조건에 남김).
  - 완벽한 순서 보장보다 "항상 최신으로 수렴"을 택했다.

재연결 스냅샷(R9.2)과 가격 변경(R9.1)도 실제 남은 수량을 실어야 한다

- `LivePinSnapshotReader.snapshot()`과 `LivePinService.changePrice()`가 예전에는 `pin.getLimitedQuantity()`(원래 한도)를 `remainingQuantity`로 실었다.
- 판매 중간에 재연결하거나 가격만 바꾸면 몇 개가 팔렸어도 남은 수량이 한도 그대로 보이는 버그였다(R13·R14를 더하며 드러났다).
- `LiveOrderGate`를 두 컴포넌트에 주입해 `pin.getLimitedQuantity() - gate.currentCount(...)`로 다시 구하게 고쳤다.
- `LivePinEventView.pinned`/`priceChanged`가 `remainingQuantity`를 인자로 받는다. 엔티티에서 바로 뽑지 않는다.

| 대안(R14 전달 방식) | 버린 이유 |
|---|---|
| 별도 `SOLD_OUT` 타입을 새로 만든다 | `remainingQuantity=0`이 이미 그 뜻이다(R13.1의 "수량 갱신"과 R14.1의 "매진"은 같은 신호의 두 표현). 타입을 늘리면 클라이언트가 두 갈래를 처리해야 한다 |
| 매진만 effectiveAt 게이트를 타게 하고 일반 수량 갱신은 즉시(또는 반대) | 일관성이 깨진다. "몇 개 남았는지"와 "매진인지"는 같은 필드(remainingQuantity)의 두 값이라 전달 규칙이 갈릴 이유가 없다 |
| QUANTITY_CHANGED도 자신만의 새 단조 증가 seq(별도 Redis 카운터)를 둔다 | 멤버(=주문) 수만큼 Redis round-trip이 늘고 클라이언트가 "두 개의 독립된 seq 계보"를 들고 다녀야 한다. "이 타입은 seq 검사를 안 한다"가 더 단순하고 WebSocket 전송 순서 보장으로 실질 위험도 낮다 |

### R13·R14·R15를 막지 않는 근거

- R13(미결제 반환, 기본 5분)
  - 이 TTL 구조가 이미 "수동적" 반환이다.
  - 능동적 반환(결제 완료/취소/만료 이벤트를 구독해 즉시 `gate.release` 호출)만 더하면 된다.
  - ZSET·Lua 스크립트는 바꾸지 않아도 된다.
  - `결제 UNKNOWN 중 수량 유지`도 같다. UNKNOWN인 동안은 `release`를 부르지 않으면 된다.
  - TTL이 지나도 유지하려면 능동적으로 TTL을 갱신하는 한 줄이면 된다(`ZADD`로 score를 다시 미래로 미는 것과 같은 연산).
- R14(매진 시 1초 내 전체 전환)
  - 지금은 게이트 거절이 그 요청을 보낸 사람에게만 보인다.
  - 전체 시청자에게 매진을 브로드캐스트하려면 `LiveOrderGate`가 매진 전이 순간(`ZCARD`가 처음 limit에 도달하는 순간)을 감지한다.
  - 이미 있는 WebSocket 발행 경로 `LivePinBroadcaster`(ADR-084)로 이벤트 하나를 더 내보내면 된다.
  - 새 전송 경로는 필요 없다.
- R15(거절 p95 200ms)
  - 이 설계가 이미 만족한다.
  - 게이트 거절은 commerce를 호출하지 않는다. `LiveOrderGate.tryReserve`가 `false`를 돌려주면 그 자리에서 예외를 던진다.
  - Redis 왕복 1회가 전부다.

### 버린 대안

| 대안 | 버린 이유 |
|---|---|
| 수량을 1로 고정하지 않고 클라이언트가 수량을 보내게 한다 | R12의 ZSET 게이트는 "멤버 수 ≤ N"만 원자적으로 본다. 수량 N인 멤버 하나를 허용하려면 ZCARD 대신 가중합을 Lua로 다시 짜야 한다. 실제 한정판 라이브커머스도 보통 1인 1건이다(스캘핑 방지). 범위를 좁혀 ADR-004가 증명한 "카디널리티 기반 원자 비교"를 재사용했다 |
| Redis 대신 MySQL `stock_reservations`(ADR-003의 `AT_PAYMENT`)를 방송 한도에도 쓴다 | 그것은 카탈로그 재고 한 벌에 대한 장부다. 같은 상품이 여러 방송에서 동시에 다른 한정 수량으로 걸릴 수 있다는 "방송-상품" 차원이 없다. broadcast_id를 더해 테이블을 넓히는 것보다 명세가 못박은 대로 Redis를 새 차원으로 쓰는 쪽이 기존 재고 장부를 안 건드린다 |
| media가 `IdempotencyService`와 같은 멱등 기구를 자체 테이블로 새로 만든다 | R32가 금지하는 "주문 로직 중복 구현"과 같은 문제다. 멱등은 주문 생성의 일부이지 media만의 관심사가 아니다. 기존 primitive를 공개 파사드로 열어 재사용하면 멱등 규칙이 order 모듈 한 곳에 머문다 |
| commerce가 HTTP로 `/payments`류 엔드포인트를 media에 노출(media가 HTTP 호출) | media·commerce는 같은 JVM·같은 jar(ADR-080)다. 프로세스 내 호출을 HTTP 왕복으로 바꿀 이유가 없다. 포트/어댑터(결정 4)로 충분하다 |

### 구현 요약

- media
  - `live.OrderPlacement`(포트)
  - `live.LiveOrderException`
  - `live.LiveOrderGate`(Redis Lua 게이트)
  - `live.LiveOrderService`(R10 판정 + R12 게이트 + R11 위임)
  - `live.web.LiveOrderController`(`POST /api/v1/live/broadcasts/{id}/orders`, ROLE_USER)
- commerce
  - `order.SpecialPriceOrderPlacement`(공개 쓰기 진입점, 멱등 래핑)
  - `order.internal.CheckoutService#createSpecialPriceOrder`
  - `live.LiveOrderPlacementAdapter`(포트 구현, split package)
  - `SecurityConfig`에 `POST .../orders` → `ROLE_USER` 규칙 추가
  - `GlobalExceptionHandler`에 `LIMITED_QUANTITY_SOLD_OUT` → 409 매핑 추가
- 새 Flyway 마이그레이션 없음(기존 테이블로 충분)
- 결제: 이 흐름이 돌려준 `orderNo`·`totalAmount`로 화면이 기존 `POST /api/v1/payments/confirm`을 변경 없이 호출한다(R11)

### 검증

단위(media, `LiveOrderServiceTest`, 11건 전부 통과)

- R10.1·R11.1: 서버 가격 사용, 장바구니 없이 1건
- R10.2: 고정 불일치/해제 시 409
- R12/R15: 게이트 거절 시 commerce 미호출
- R12: 확정 실패 시 release, 재고정 세대 분리, recordOrder만 실패해도 release하지 않음
- R13.1·R14.1: 주문 성공 시 남은 수량 방송
- R14.1: 매진 방송
- R14.2: 매진 중 주문 거절

단위(media, `LiveOrderHoldReconcilerTest`, 4건 전부 통과)

- `MutableClock`으로 "5분 지남"을 결정적으로 재현한다.
- R13.1: 미결제 반환 + 방송
- R13.2: UNKNOWN 유지
- PAID 영구화
- 아직 안 지난 홀드는 평가하지 않음

실 동시성: 두 클래스가 같은 시나리오를 서로 다른 인프라로 확인한다(둘 다 유지).

- `LiveOrderConcurrencyTest`(`@Tag("integration")`, Testcontainers MySQL+Redis)
  - 로컬·Docker 있는 CI용이다.
  - 이 b-studio 샌드박스에는 Docker가 없어 실행할 수 없다.
  - `integrationTest`가 "Could not find a valid Docker environment"로 실패한다. 이 저장소의 기존 Testcontainers 기반 테스트 전부에 해당하는 샌드박스 제약이고 이 변경의 결함이 아니다.
- `LiveOrderConcurrencySandboxTest`(2026-10-08 추가)
  - Testcontainers 없이 샌드박스에 떠 있는 실 mysql·redis 애드온에 평범한 `@SpringBootTest`로 붙는다.
  - `SPRING_DATASOURCE_URL=jdbc:mysql://mysql:...` 등 앱이 쓰는 환경변수를 그대로 물려받는다.
  - `@EnabledIfEnvironmentVariable`로 그 환경변수가 없는 로컬·CI에서는 자동으로 건너뛴다.
  - 기본 `test` 게이트에서 실제로 실행되고 통과한다(3건: R12.1·R12.2·재고정 수정 확인).
  - R12의 핵심 보장(확정 합계 ≤ N)을 이 저장소가 처음으로 게이트에서 직접 확인했다.
  - 테스트 데이터(상품·방송·주문·멱등키·Redis 키)는 `@AfterEach`에서 전부 지운다.
- `LiveOrderHoldReconciliationSandboxTest`(2026-10-09 추가, 같은 방식)
  - `app.live.order.hold-ttl=300ms`로 오버라이드해 5분을 실제로 기다리지 않는다.
  - 기본 `test` 게이트에서 실행·통과한다(4건): R13.1(미결제 반환), R13.2(UNKNOWN 유지), PAID 영구화(두 번 평가해도 유지), R14.1(마지막 1개 확정 시 매진 방송).
  - 이 테스트가 "키 TTL이 PAID 홀드까지 지운다" 결함을 드러냈다(결정 7 "어긋남 1").
  - `LivePinBroadcaster`는 `@MockBean` 대신 이 테스트 안에서 `LiveOrderService`·`LiveOrderHoldReconciler`를 직접 생성해(다른 의존은 실 스프링 빈 그대로) 가짜로 바꿨다.
  - 그 인터페이스를 `@MockBean`으로 바꾸면 `LivePinWebSocketConfig`가 콘크리트 타입(`LivePinWebSocketHandler`)으로 의존하는 빈이 통째로 사라져 컨텍스트가 뜨지 않는다(실제로 걸렸다).

실 경로(`tools/run-live-order-stock.sh`, 2026-10-08·09 두 차례 실행)

- 스크립트는 k6가 있으면 k6를, 없으면(이 샌드박스) curl 백그라운드 프로세스로 동등한 동시 요청을 만든다.
- 2026-10-08(최초, 재고정 수정 전 틀)
  - R12.1: 방송 생성 → 실 RTMP 송출로 LIVE 전이 → 상품 1을 한정 5개로 고정 → 서로 다른 계정 15명 동시 주문 → 확정(201) 5건, 거절(409) 10건(거절 본문 `{"code":"LIMITED_QUANTITY_SOLD_OUT", ...}`)
  - R12.2: 같은 멱등 키 4회 → 네 응답 모두 같은 `orderNo`
  - R10.2: 고정 해제 직후 주문 → 409 `NOTHING_PINNED`
  - R5.2: 인증 헤더 없이 주문 → 401
- 2026-10-09(재고정 수정 후, 스크립트에 2차 라운드 추가)
  - 같은 방송에서 1차(한정 5개, 동시 15명) → 확정 5, 거절 10
  - 고정 해제 → 같은 상품을 한정 8개로 재고정
  - 2차(동시 20명) → 확정 8, 거절 12
  - 재고정 결함이 남아 있었다면 2차가 1차의 완판 홀드를 물려받아 8에 못 미쳤을 것이다.
  - 8개 전부 새로 확정돼 수정이 실 경로에서도 지켜짐을 확인했다.
- 명세의 실제 수치(한정 50개, 동시 1,000명)는 k6가 있는 환경에서 `LIMIT=50 LIMIT2=80 VUS=1000 ./tools/run-live-order-stock.sh`로 재현할 수 있다.
- 이 샌드박스 확인은 같은 메커니즘을 더 작은 배수로 증명했다.

### 다시 볼 조건

- Redis가 완전히 죽으면(fail-closed) 그 방송의 "바로 주문"이 전부 거절된다.
  - 가용성보다 정합성을 택한 결과다.
  - Redis 이중화·Sentinel 구성은 이번 범위 밖이다.
- 수량 1 고정은 한 사용자가 다른 멱등 키로 여러 번 주문해 N개 중 여러 개를 가져가는 것을 막지 못한다.
  - "사용자당 한정"이 필요해지면 ZSET 멤버를 멱등 키 대신 `userId`로 바꾸는 별도 규칙을 더한다.
  - 이번 범위 밖이다. R12는 "총량 N"만 요구한다.
- 같은 방송을 다시 고정하면 Redis 홀드 키가 겹치던 문제는 해결됨(위 "2026-10-09 수정" 절, `LivePin.generation`으로 Redis 키 분리).
- R14(매진 전체 전환)는 처음에 설계만 제시했고 구현은 해결됨(위 "2026-10-09(계속)" 절, 결정 8).
- `recordOrder` 실패 창(결정 7 "어긋남 2")
  - 주문 생성 직후 홀드를 주문번호와 엮는 단계만 실패하면 조정자가 나중에 "기록 없음"으로 보고 반환할 수 있다.
  - 발생 확률이 낮다고 보고 보강하지 않았다.
- `QUANTITY_CHANGED`는 seq 역행 검사를 하지 않는다(결정 8).
  - WebSocket 전송 순서(TCP)에 기댄 설계다.
  - 재연결 경합 등으로 아주 드물게 오래된 수량 값이 잠깐 보일 수 있다.
  - 다음 갱신이나 재연결 스냅샷이 고친다.
- R13 반환·확정은 폴링(기본 5초)이다. 이벤트 구독이 아니다.
  - 결제 확정 직후 즉시 영구화되지 않고 다음 폴링까지 최대 5초 걸릴 수 있다.
  - TTL 5분 대비 무시할 수준이라고 보고 그대로 뒀다.
  - 더 빠른 반영이 필요하면 `PaymentRecoveredEvent` 같은 기존 결제 이벤트를 구독하는 쪽으로 바꾼다. 지금은 R32를 지키려 새 구독을 늘리지 않았다.
- 방송 전체 "매진" 배너와 버튼 비활성화 UI는 이번에 만들지 않았다.
  - `apps/web/components/LiveViewer.tsx`의 고정 카드가 "매진" 문구로 바뀌는 것까지만 했다.
  - R11의 "바로 주문" 버튼도 아직 화면에 없다(백엔드 엔드포인트만 있다). "주문 버튼 비활성화"는 이번 범위에서 확인할 대상이 없었다.
  - 버튼 UI는 R11 프런트엔드 작업(이번 요청 범위 밖)과 함께 마무리한다.
