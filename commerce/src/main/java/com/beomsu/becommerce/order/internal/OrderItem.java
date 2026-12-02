package com.beomsu.becommerce.order.internal;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 주문 항목 — 주문 시점의 상품 정보를 <b>스냅샷</b>으로 고정한다.
 *
 * <p>상품명·단가를 주문 시점 값으로 복사해 두므로, 이후 상품 가격이 바뀌어도 이 주문의
 * 금액·정산·환불 기준은 불변이다. 환불과 정산은 주문 당시의 거래 사실을 읽어야 하고, 지금의 카탈로그로
 * 다시 계산하면 그사이 바뀐 가격이 과거 거래에 섞인다(velog @roycewon의 ProductSnapshot과 같은 원리).
 */
@Entity
@Table(name = "order_items")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OrderItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id", nullable = false)
    private Order order;

    @Column(nullable = false)
    private long productId;

    /** ★ 스냅샷: 주문 시점 상품명 */
    @Column(nullable = false, length = 200)
    private String productName;

    /** ★ 스냅샷: 주문 시점 단가 */
    @Column(nullable = false)
    private long unitPrice;

    @Column(nullable = false)
    private int quantity;

    /** 플랫폼 직판의 판매자 id(V49). order 모듈은 seller 모듈을 모르므로 같은 값을 여기 둔다. */
    public static final long PLATFORM_SELLER_ID = 1L;

    /** ★ 스냅샷: 주문 시점 판매자. 정산이 누구에게 줄지를 이 값으로 정한다. */
    @Column(name = "seller_id", nullable = false)
    private long sellerId = PLATFORM_SELLER_ID;

    /** 이 줄에 안분된 쿠폰 할인(ADR-089). 쿠폰이 없으면 0. */
    @Column(nullable = false)
    private long couponDiscount;

    /** 그중 플랫폼 부담분. 판매자 부담분은 {@code couponDiscount - platformFundedDiscount}. */
    @Column(nullable = false)
    private long platformFundedDiscount;

    /** 줄 단위 취소 시각. 취소되지 않았으면 null. */
    @Column
    private Instant canceledAt;

    private OrderItem(long productId, String productName, long unitPrice, int quantity) {
        if (quantity <= 0) {
            throw new OrderException("INVALID_REQUEST", "수량은 1 이상이어야 합니다: " + quantity);
        }
        if (unitPrice < 0) {
            throw new OrderException("INVALID_REQUEST", "단가는 음수일 수 없습니다: " + unitPrice);
        }
        this.productId = productId;
        this.productName = productName;
        this.unitPrice = unitPrice;
        this.quantity = quantity;
    }

    public static OrderItem of(long productId, String productName, long unitPrice, int quantity) {
        return new OrderItem(productId, productName, unitPrice, quantity);
    }

    /** 판매자를 함께 스냅샷한다. */
    public static OrderItem of(long productId, String productName, long unitPrice, int quantity, long sellerId) {
        OrderItem item = new OrderItem(productId, productName, unitPrice, quantity);
        item.sellerId = sellerId;
        return item;
    }

    /** 쿠폰 안분 결과를 적는다. Order 애그리거트가 주문 생성 때 한 번만 부른다. */
    void applyCoupon(long discount, long platformFunded) {
        if (discount < 0 || platformFunded < 0 || platformFunded > discount || discount > subtotal()) {
            throw new IllegalStateException("쿠폰 안분이 줄 불변식을 깨뜨립니다: 할인 %d, 플랫폼 %d, 소계 %d"
                    .formatted(discount, platformFunded, subtotal()));
        }
        this.couponDiscount = discount;
        this.platformFundedDiscount = platformFunded;
    }

    /** 판매자 부담분. */
    public long sellerFundedDiscount() {
        return couponDiscount - platformFundedDiscount;
    }

    public boolean isCanceled() {
        return canceledAt != null;
    }

    void markCanceled(Instant at) {
        if (this.canceledAt == null) {
            this.canceledAt = at;
        }
    }

    LineCancelCalculator.Line asCalculatorLine() {
        return new LineCancelCalculator.Line(subtotal(), couponDiscount, platformFundedDiscount, isCanceled());
    }

    /** 소유 주문을 귀속시킨다(양방향 연관관계 설정). Order 애그리거트 내부에서만 호출한다. */
    void belongTo(Order order) {
        this.order = order;
    }

    /** 이 항목의 소계(단가 × 수량). 오버플로 시 조용히 뒤집히지 않고 예외를 던진다. */
    public long subtotal() {
        try {
            return Math.multiplyExact(unitPrice, (long) quantity);
        } catch (ArithmeticException e) {
            throw new OrderException("AMOUNT_OVERFLOW", "주문 금액이 허용 범위를 초과했습니다.");
        }
    }
}
