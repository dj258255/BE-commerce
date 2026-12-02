package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.settlement.internal.SettlementService;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 플랫폼 부담 쿠폰분이 실제 주문 · 결제 · 이벤트 · 정산 배치를 거쳐 판매자 정산에 들어가는지 본다(#510).
 *
 * <p>상품 A 10,000 × 2, B 10,000, C 10,000(소계 40,000)에 PLATFORM3000(플랫폼 전액 부담 3,000원).
 * 고객은 37,000원을 내고 플랫폼이 3,000원을 채우므로 판매자 지급 기준액은 쿠폰이 없을 때와 같은 40,000원이어야 한다.
 */
@Tag("integration")
@SpringBootTest
class CouponSettlementMySqlTest extends StockReservationTestSupport {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "CouponSettlement");
    }

    @Autowired CancelService cancelService;
    @Autowired SettlementService settlementService;

    /**
     * 정산 뒤 줄 취소 테스트가 남긴 회수 대기분은 같은 판매자(플랫폼 직판)의 다음 정산에 정상적으로 반영된다.
     * 테스트마다 총액을 따로 보려고 대기분을 비운다.
     */
    @org.junit.jupiter.api.BeforeEach
    void clearPendingAdjustments() {
        jdbc.update("DELETE FROM settlement_adjustments WHERE status = 'PENDING'");
    }

    private record Placed(String orderNo, long userId, long a, long b, long c) {
    }

    private Placed paidOrder(String couponCode, long paid) {
        long a = product(5);
        long b = product(5);
        long c = product(5);
        long u = user();
        List<OrderLine> lines = List.of(new OrderLine(a, 2), new OrderLine(b, 1), new OrderLine(c, 1));
        String orderNo = (couponCode == null
                ? checkoutService.createOrder(u, lines)
                : checkoutService.createOrder(u, lines, couponCode)).orderNo();
        checkoutService.confirm(orderNo, "pk-" + UUID.randomUUID(), Money.krw(paid), 0, 0, u);
        awaitItem(orderNo);
        return new Placed(orderNo, u, a, b, c);
    }

    private void awaitItem(String orderNo) {
        await().atMost(15, TimeUnit.SECONDS).until(() -> jdbc.queryForObject(
                "SELECT COUNT(*) FROM settlement_items WHERE order_no = ?", Integer.class, orderNo) == 1);
    }

    private Map<String, Object> item(String orderNo) {
        return jdbc.queryForMap("""
                SELECT amount, platform_subsidy, last_coupon_seq, status, settlement_id
                FROM settlement_items WHERE order_no = ?""", orderNo);
    }

    private long itemId(String orderNo, long productId) {
        return jdbc.queryForObject("""
                SELECT oi.id FROM order_items oi JOIN orders o ON o.id = oi.order_id
                WHERE o.order_no = ? AND oi.product_id = ?""", Long.class, orderNo, productId);
    }

    private long settledGross(String orderNo, LocalDate date) {
        settlementService.confirmSettlement(orderNo, date);
        settlementService.settle(date);
        return jdbc.queryForObject("""
                SELECT s.gross_amount FROM settlements s JOIN settlement_items i ON i.settlement_id = s.id
                WHERE i.order_no = ?""", Long.class, orderNo);
    }

    @Test
    @DisplayName("플랫폼 전액 부담 쿠폰 주문의 판매자 정산 총액 = 쿠폰 없는 같은 주문의 총액")
    void platformFundedCouponPaysSellerLikeNoCoupon() {
        Placed coupon = paidOrder("PLATFORM3000", 37_000);
        Placed plain = paidOrder(null, 40_000);

        assertThat(item(coupon.orderNo()))
                .containsEntry("amount", 37_000L)
                .containsEntry("platform_subsidy", 3_000L);
        assertThat(item(plain.orderNo())).containsEntry("platform_subsidy", 0L);

        long couponGross = settledGross(coupon.orderNo(), LocalDate.of(2031, 1, 6));
        long plainGross = settledGross(plain.orderNo(), LocalDate.of(2031, 1, 7));
        assertThat(couponGross).isEqualTo(40_000L).isEqualTo(plainGross);
    }

    @Test
    @DisplayName("판매자 전액 부담 쿠폰은 부담분이 0 이라 판매자 총액이 고객 결제액(37,000)과 같다")
    void sellerFundedCouponReducesSellerRevenue() {
        Placed coupon = paidOrder("SELLER3000", 37_000);

        assertThat(item(coupon.orderNo())).containsEntry("platform_subsidy", 0L);
        assertThat(settledGross(coupon.orderNo(), LocalDate.of(2031, 1, 8))).isEqualTo(37_000L);
    }

    @Test
    @DisplayName("정산 전 줄 취소: 결제액은 9,250, 부담분은 750 줄어 남은 줄의 정가(30,000)로 집계된다")
    void lineCancelBeforeSettlementLowersSubsidy() {
        Placed p = paidOrder("PLATFORM3000", 37_000);

        cancelService.cancelLine(p.orderNo(), itemId(p.orderNo(), p.b()), "변심", p.userId());

        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() -> assertThat(item(p.orderNo()))
                .containsEntry("amount", 27_750L)
                .containsEntry("platform_subsidy", 2_250L)
                .containsEntry("last_coupon_seq", 1));
        assertThat(settledGross(p.orderNo(), LocalDate.of(2031, 1, 9))).isEqualTo(30_000L);
    }

    @Test
    @DisplayName("정산 뒤 줄 취소: 결제 취소 회수 9,250 + 부담분 회수 750 = 그 줄의 정가 10,000 이 다음 정산에서 빠진다")
    void lineCancelAfterSettlementClawsBackBoth() {
        Placed p = paidOrder("PLATFORM3000", 37_000);
        assertThat(settledGross(p.orderNo(), LocalDate.of(2031, 1, 10))).isEqualTo(40_000L);

        cancelService.cancelLine(p.orderNo(), itemId(p.orderNo(), p.b()), "변심", p.userId());

        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() -> assertThat(jdbc.queryForList("""
                SELECT kind, adjustment_amount FROM settlement_adjustments
                WHERE order_no = ? AND status = 'PENDING' ORDER BY kind""", p.orderNo()))
                .extracting(r -> r.get("kind") + ":" + r.get("adjustment_amount"))
                .containsExactly("CANCEL:-9250", "COUPON_SUBSIDY:-750"));
    }
}
