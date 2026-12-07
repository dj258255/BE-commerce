package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.shared.AppClock;

import com.beomsu.becommerce.payment.internal.Payment;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.shared.Ulid;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 주문 애그리거트 — 금액 위변조 검증의 기준값인 {@code totalAmount}의 소유자.
 *
 * <p>상태 전이는 {@link #transitionTo}를 통해서만 일어나며, {@link OrderStatus}의 허용 전이표를
 * 위반하면 예외가 난다({@code Payment}와 동일한 가드 방식). 낙관적 락({@code @Version})으로
 * 동시 전이를 감지한다. 결제 금액 검증({@link #verifyAmount})은 total_amount의 소유자인
 * 주문이 직접 담당한다.
 */
@Entity
@Table(name = "orders")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Order {

    /** 유효시간 — PG의 EXPIRED 정책(30분)과 동기화 */
    private static final Duration EXPIRY = Duration.ofMinutes(30);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 가맹점 채번(ULID). PG의 orderId로 그대로 사용하며 외부에 노출되는 식별자다. */
    @Column(nullable = false, length = 64, unique = true)
    private String orderNo;

    @Column(nullable = false)
    private long userId;

    /**
     * 최종 결제 예정 금액 = order_items 소계의 합 - 쿠폰 할인. 금액 위변조 검증의 기준값.
     * 쿠폰이 없으면 소계의 합과 같다.
     */
    @Column(nullable = false)
    private long totalAmount;

    /** 이 주문의 판매자. 한 주문은 한 판매자만 담는다(정산 항목이 결제 한 건당 한 행이라서). */
    @Column(name = "seller_id", nullable = false)
    private long sellerId = OrderItem.PLATFORM_SELLER_ID;

    // ---- 쿠폰 조건 스냅샷(ADR-089). 취소하는 날 쿠폰 설정이 바뀌어도 이 값으로 환불과 정산을 계산한다 ----

    @Column(length = 40)
    private String couponCode;

    @Column(nullable = false)
    private long couponDiscount;

    @Column(nullable = false)
    private long couponMinOrderAmount;

    @Column(nullable = false)
    private int couponPlatformShareBps;

    /** 줄 취소로 문턱이 깨져 남은 줄의 할인을 회수했나(CLAWBACK 정책). 회수 뒤 남은 줄은 정가로 산 것이다. */
    @Column(nullable = false)
    private boolean couponVoided;

    /** 쿠폰 몫(남은 플랫폼 부담분)이 바뀐 횟수. 정산이 늦게 온 옛 변경을 가린다. */
    @Column(nullable = false)
    private int couponSeq;

    /**
     * 줄 단위 취소가 진행 중인지(#509). 계획 단계가 세우고 정산이 내린다. 카드 취소는 계획과 정산 사이에 나가므로,
     * 같은 주문의 다른 줄 취소가 그 사이에 옛 상태로 계획을 세우지 못하게 막는다. 앱이 죽어 내려가지 못하면
     * 임대 시간이 지난 뒤 다음 요청이 가져간다.
     */
    @Column(name = "line_cancel_started_at")
    private Instant lineCancelStartedAt;

    @Column(nullable = false, length = 3)
    private String currency = "KRW";

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private OrderStatus status;

    @Version
    private long version;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    /** 만료 예정 시각(생성 + 30분). 만료 배치가 이 값으로 EXPIRED 대상을 스캔한다. */
    @Column(nullable = false)
    private Instant expiresAt;

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    private final List<OrderItem> items = new ArrayList<>();

    private Order(long userId) {
        Instant now = AppClock.now();
        this.orderNo = Ulid.generate();
        this.userId = userId;
        this.status = OrderStatus.PENDING_PAYMENT;
        this.createdAt = now;
        this.updatedAt = now;
        this.expiresAt = now.plus(EXPIRY);
    }

    /**
     * 주문 생성 — 항목 소계의 합으로 totalAmount를 계산하고 PENDING_PAYMENT 상태로 만든다.
     * 재고는 여기서 차감하지 않는다(ADR-003: 승인 성공 시 차감).
     */
    public static Order create(long userId, List<OrderItem> items) {
        return create(userId, items, null);
    }

    /**
     * 쿠폰을 붙여 주문을 만든다. {@code coupon} 이 null 이면 쿠폰 없는 주문이다.
     *
     * <p>할인은 줄 금액 비율로 안분하고({@link CouponAllocator}), 줄마다 플랫폼 몫과 판매자 몫으로 나눈다
     * ({@link CouponFunding}). 결제 예정 금액은 소계의 합에서 할인을 뺀 값이다.
     */
    public static Order create(long userId, List<OrderItem> items, CouponTerms coupon) {
        if (items == null || items.isEmpty()) {
            throw new OrderException("INVALID_REQUEST", "주문 항목이 비어 있습니다.");
        }
        long seller = items.get(0).getSellerId();
        if (items.stream().anyMatch(i -> i.getSellerId() != seller)) {
            throw new OrderException("SELLER_MIXED",
                    "한 주문에는 한 판매자의 상품만 담을 수 있습니다. 판매자별로 나눠 주문해 주세요.");
        }
        Order order = new Order(userId);
        order.sellerId = seller;
        for (OrderItem item : items) {
            order.addItem(item);
        }
        if (coupon != null) {
            order.applyCoupon(coupon);
        }
        return order;
    }

    private void applyCoupon(CouponTerms coupon) {
        long gross = this.totalAmount;
        if (gross < coupon.minOrderAmount()) {
            throw new OrderException("COUPON_MIN_ORDER_NOT_MET",
                    "쿠폰은 %d원 이상 주문에 쓸 수 있습니다(현재 %d원).".formatted(coupon.minOrderAmount(), gross));
        }
        if (coupon.discountAmount() >= gross) {
            // 결제액이 0 이 되면 결제(승인) 사건이 없어 정산 항목이 생기지 않는다. 플랫폼 부담분을 줄 곳이 사라진다.
            throw new OrderException("COUPON_EXCEEDS_ORDER", "쿠폰 할인이 주문 금액보다 작아야 합니다.");
        }
        long[] subtotals = items.stream().mapToLong(OrderItem::subtotal).toArray();
        long[] discounts = CouponAllocator.allocate(coupon.discountAmount(), subtotals);
        for (int i = 0; i < items.size(); i++) {
            items.get(i).applyCoupon(discounts[i],
                    CouponFunding.platformShare(discounts[i], coupon.platformShareBps()));
        }
        this.couponCode = coupon.code();
        this.couponDiscount = coupon.discountAmount();
        this.couponMinOrderAmount = coupon.minOrderAmount();
        this.couponPlatformShareBps = coupon.platformShareBps();
        this.totalAmount = gross - coupon.discountAmount();
    }

    private void addItem(OrderItem item) {
        item.belongTo(this);
        this.items.add(item);
        try {
            this.totalAmount = Math.addExact(this.totalAmount, item.subtotal());
        } catch (ArithmeticException e) {
            throw new OrderException("AMOUNT_OVERFLOW", "주문 금액이 허용 범위를 초과했습니다.");
        }
    }

    /**
     * 금액 위변조 검증 — successUrl로 돌아온 금액과 주문 금액이 일치하는지 확인한다.
     * order가 total_amount의 소유자이므로 검증도 여기서 수행한다.
     */
    public void verifyAmount(Money requested) {
        if (requested.minorUnit() != totalAmount) {
            throw OrderException.amountMismatch(totalAmount, requested.minorUnit());
        }
    }

    /**
     * 소유권 검증 — 요청한 사용자가 이 주문의 주인인지 확인한다. 인증된 principal에서 얻은 userId를
     * 넘겨받아, 남의 주문을 결제·조작(IDOR)하는 것을 막는다. 결제·포인트 차감 <b>이전에</b> 호출한다.
     */
    public void verifyOwner(long userId) {
        if (this.userId != userId) {
            throw OrderException.notOwner(orderNo);
        }
    }

    /** PENDING_PAYMENT → PAYMENT_IN_PROGRESS. 승인 진행 잠금(이중 지불 차단). */
    public void startPayment() {
        transitionTo(OrderStatus.PAYMENT_IN_PROGRESS);
    }

    /** PAYMENT_IN_PROGRESS → PAID. 승인 성공 확정. */
    public void markPaid() {
        transitionTo(OrderStatus.PAID);
    }

    /** PAYMENT_IN_PROGRESS → PENDING_PAYMENT. 승인 명시 실패 시 재시도를 위해 복귀시킨다. */
    public void revertToPending() {
        transitionTo(OrderStatus.PENDING_PAYMENT);
    }

    /** → FAILED. 승인 실패 확정(재시도 불가). */
    public void markFailed() {
        transitionTo(OrderStatus.FAILED);
    }

    /** PENDING_PAYMENT → EXPIRED. 유효시간 경과(만료 배치). */
    public void markExpired() {
        transitionTo(OrderStatus.EXPIRED);
    }

    /** PAID → CANCELED. 결제 취소에 따른 주문 취소. */
    public void cancel() {
        transitionTo(OrderStatus.CANCELED);
    }

    private void transitionTo(OrderStatus target) {
        if (!status.canTransitionTo(target)) {
            throw OrderException.invalidTransition(status, target);
        }
        this.status = target;
        this.updatedAt = AppClock.now();
    }

    /**
     * 복구를 시도했다는 사실만 남긴다. <b>상태는 안 바꾼다.</b>
     *
     * <p>복구 배치는 "이 시간 이상 머문 주문"을 <b>updatedAt 으로</b> 고른다. 그래서 시도가
     * 실패해도 이 값을 안 건드리면 그 주문이 <b>다음 회차에도 같은 앞자리를 차지</b>한다.
     * 상한이 100건인데 앞의 100건이 계속 실패하면 101번째는 영영 차례가 안 온다.
     * 실패를 여기 적어 두면 두 가지가 같이 해결된다 — 다음 시도까지 유예가 생기고
     * (다시 임계 시간을 채워야 한다), 정렬에서 뒤로 밀려 다른 건에 차례가 간다.
     */
    public void markRecoveryAttempted() {
        this.updatedAt = AppClock.now();
    }

    /**
     * 부분취소 시도 — <b>상태는 바꾸지 않고 버전만 올린다.</b>
     *
     * <p>부분취소는 상태 전이가 없어 저장이 일어나지 않고, 그러면 주문의 {@code @Version} 이 동시 실행을
     * 직렬화하지 못한다. 포인트·월렛 환불은 부분취소가 여러 번 가능해 의도적으로 비멱등이라, 같은 주문의
     * 동시 부분취소가 겹치면 <b>둘 다 환불해 이중 환불</b>이 된다. {@code updatedAt} 을 갱신해 dirty 로
     * 만들고 호출부가 {@code saveAndFlush} 하면 버전이 올라, 늦게 커밋하는 쪽이 낙관 충돌로 환불째
     * 롤백된다 — 전액취소가 상태 전이 저장으로 이미 받는 것과 같은 직렬화다.
     */
    public void markCancelAttempted() {
        this.updatedAt = AppClock.now();
    }

    public boolean hasCoupon() {
        return couponCode != null;
    }

    /**
     * 남은(취소되지 않은) 줄의 플랫폼 부담분 합계. 판매자가 고객 결제액 외에 플랫폼에서 받아야 할 돈이다.
     * 할인을 회수했으면 남은 줄은 정가로 낸 것이라 0 이다.
     */
    public long platformSubsidy() {
        if (couponVoided) {
            return 0L;
        }
        long sum = 0;
        for (OrderItem item : items) {
            if (!item.isCanceled()) {
                sum = Math.addExact(sum, item.getPlatformFundedDiscount());
            }
        }
        return sum;
    }

    /** 남은 줄이 지금까지 낸 금액의 합. 결제 수단별 잔액의 합과 같아야 한다. */
    public long remainingPaid() {
        long sum = 0;
        for (OrderItem item : items) {
            if (!item.isCanceled()) {
                sum = Math.addExact(sum, item.subtotal() - (couponVoided ? 0 : item.getCouponDiscount()));
            }
        }
        return sum;
    }

    public boolean hasCanceledLine() {
        return items.stream().anyMatch(OrderItem::isCanceled);
    }

    /** 줄 취소 결과를 미리 계산한다. 상태는 바꾸지 않는다. */
    /** 줄 취소 진행 표식을 세운다. 살아 있는 표식이 있으면 거절한다. 동시에 세우면 {@code @Version} 이 한쪽만 통과시킨다. */
    public void claimLineCancel(Instant now, java.time.Duration lease) {
        if (lineCancelStartedAt != null && lineCancelStartedAt.plus(lease).isAfter(now)) {
            throw new OrderException("CANCEL_IN_PROGRESS", "같은 주문의 다른 취소가 진행 중입니다. 잠시 뒤 다시 시도해 주세요.");
        }
        this.lineCancelStartedAt = now;
        this.updatedAt = now;
    }

    public void releaseLineCancel() {
        this.lineCancelStartedAt = null;
    }

    public LineCancelCalculator.Outcome previewLineCancel(long orderItemId,
                                                         LineCancelCalculator.BelowMinimumPolicy policy) {
        return LineCancelCalculator.cancel(
                items.stream().map(OrderItem::asCalculatorLine).toList(),
                indexOf(orderItemId), couponMinOrderAmount, couponVoided, policy);
    }

    /**
     * 줄 취소를 반영한다. 쿠폰 주문이면 쿠폰 몫이 바뀐 것이므로 순번을 올린다.
     *
     * @return 취소한 줄
     */
    public OrderItem applyLineCancel(long orderItemId, LineCancelCalculator.Outcome outcome) {
        OrderItem item = items.get(indexOf(orderItemId));
        if (item.isCanceled()) {
            throw new OrderException("LINE_ALREADY_CANCELED", "이미 취소된 줄입니다.");
        }
        item.markCanceled(AppClock.now());
        if (outcome.voidsCoupon()) {
            this.couponVoided = true;
        }
        if (hasCoupon()) {
            this.couponSeq += 1;
        }
        this.updatedAt = AppClock.now();
        return item;
    }

    private int indexOf(long orderItemId) {
        for (int i = 0; i < items.size(); i++) {
            Long id = items.get(i).getId();
            if (id != null && id == orderItemId) {
                return i;
            }
        }
        throw new OrderException("ORDER_ITEM_NOT_FOUND", "주문에 없는 항목입니다: " + orderItemId);
    }

    public Money totalAsMoney() {
        return Money.krw(totalAmount);
    }

    public List<OrderItem> getItems() {
        return List.copyOf(items);
    }
}
