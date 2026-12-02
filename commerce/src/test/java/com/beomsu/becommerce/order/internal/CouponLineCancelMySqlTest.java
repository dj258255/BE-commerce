package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 쿠폰 주문의 줄 단위 취소를 실 MySQL 로 끝까지 돌린다(#509).
 *
 * <p>상품 A 10,000 × 2, B 10,000, C 10,000 에 PLATFORM3000(3,000원, 문턱 30,000, 플랫폼 전액 부담).
 * 안분 1,500 · 750 · 750, 카드 결제 37,000. 마이그레이션(V84)이 만든 열에 스냅샷이 남고, 줄 취소가
 * 그 스냅샷만 읽어 환불액을 정하는지 본다.
 */
@Tag("integration")
@SpringBootTest
class CouponLineCancelMySqlTest extends StockReservationTestSupport {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "CouponLineCancel");
    }

    @Autowired CancelService cancelService;
    @Autowired PaymentService paymentService;

    private record Placed(String orderNo, long userId, long a, long b, long c) {
    }

    private Placed paidCouponOrder() {
        long a = product(5);
        long b = product(5);
        long c = product(5);
        long u = user();
        String orderNo = checkoutService.createOrder(u,
                List.of(new OrderLine(a, 2), new OrderLine(b, 1), new OrderLine(c, 1)), "PLATFORM3000").orderNo();
        checkoutService.confirm(orderNo, "pk-" + UUID.randomUUID(), Money.krw(37_000), 0, 0, u);
        return new Placed(orderNo, u, a, b, c);
    }

    private long itemId(String orderNo, long productId) {
        return jdbc.queryForObject("""
                SELECT oi.id FROM order_items oi JOIN orders o ON o.id = oi.order_id
                WHERE o.order_no = ? AND oi.product_id = ?""", Long.class, orderNo, productId);
    }

    @Test
    @DisplayName("주문 시점 쿠폰 조건과 줄별 할인 · 플랫폼 몫이 DB 에 남는다")
    void snapshotIsPersisted() {
        Placed p = paidCouponOrder();

        assertThat(jdbc.queryForMap("""
                SELECT total_amount, coupon_code, coupon_discount, coupon_min_order_amount,
                       coupon_platform_share_bps, coupon_voided, coupon_seq
                FROM orders WHERE order_no = ?""", p.orderNo()))
                .containsEntry("total_amount", 37_000L)
                .containsEntry("coupon_code", "PLATFORM3000")
                .containsEntry("coupon_discount", 3_000L)
                .containsEntry("coupon_min_order_amount", 30_000L)
                .containsEntry("coupon_platform_share_bps", 10_000)
                .containsEntry("coupon_voided", false)
                .containsEntry("coupon_seq", 0);
        assertThat(jdbc.queryForList("""
                SELECT oi.coupon_discount FROM order_items oi JOIN orders o ON o.id = oi.order_id
                WHERE o.order_no = ? ORDER BY oi.id""", Long.class, p.orderNo()))
                .containsExactly(1_500L, 750L, 750L);
        assertThat(orderStatus(p.orderNo())).isEqualTo("PAID");
    }

    @Test
    @DisplayName("B 를 취소하면 9,250 을 돌려주고 B 재고만 돌아오며, 문턱을 지킨 채 C 를 취소해도 9,250 이다(유지 정책)")
    void lineCancelsRefundSnapshotAmounts() {
        Placed p = paidCouponOrder();
        int stockA = stock(p.a());
        int stockB = stock(p.b());

        cancelService.cancelLine(p.orderNo(), itemId(p.orderNo(), p.b()), "변심", p.userId());

        assertThat(paymentService.cardBalance(p.orderNo())).isEqualTo(37_000 - 9_250);
        assertThat(stock(p.b())).isEqualTo(stockB + 1);
        assertThat(stock(p.a())).isEqualTo(stockA);
        assertThat(orderStatus(p.orderNo())).isEqualTo("PAID");

        // 남은 상품 합 20,000 < 문턱 30,000. 기본 정책(keep)은 할인을 회수하지 않는다
        cancelService.cancelLine(p.orderNo(), itemId(p.orderNo(), p.c()), "변심", p.userId());

        assertThat(paymentService.cardBalance(p.orderNo())).isEqualTo(18_500);
        assertThat(jdbc.queryForObject("SELECT coupon_voided FROM orders WHERE order_no = ?",
                Boolean.class, p.orderNo())).isFalse();
        assertThat(jdbc.queryForObject("SELECT coupon_seq FROM orders WHERE order_no = ?",
                Integer.class, p.orderNo())).isEqualTo(2);
    }

    @Test
    @DisplayName("이미 취소한 줄을 다시 취소하면 거절하고 돈은 그대로다")
    void cancelingSameLineTwiceIsRejected() {
        Placed p = paidCouponOrder();
        long b = itemId(p.orderNo(), p.b());
        cancelService.cancelLine(p.orderNo(), b, "변심", p.userId());

        assertThatThrownBy(() -> cancelService.cancelLine(p.orderNo(), b, "변심", p.userId()))
                .isInstanceOf(OrderException.class)
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("LINE_ALREADY_CANCELED"));
        assertThat(paymentService.cardBalance(p.orderNo())).isEqualTo(37_000 - 9_250);
    }

    @Test
    @DisplayName("마지막 줄까지 취소하면 환불 합이 결제액과 같고 주문이 닫힌다")
    void cancelingEveryLineRefundsEverything() {
        Placed p = paidCouponOrder();

        cancelService.cancelLine(p.orderNo(), itemId(p.orderNo(), p.b()), "변심", p.userId());
        cancelService.cancelLine(p.orderNo(), itemId(p.orderNo(), p.c()), "변심", p.userId());
        CancelResult last = cancelService.cancelLine(p.orderNo(), itemId(p.orderNo(), p.a()), "변심", p.userId());

        assertThat(last.fullyCanceled()).isTrue();
        assertThat(paymentService.cardBalance(p.orderNo())).isZero();
        assertThat(orderStatus(p.orderNo())).isEqualTo("CANCELED");
    }
}
