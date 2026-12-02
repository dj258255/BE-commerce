package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.order.OrderCouponSubsidyChangedEvent;
import com.beomsu.becommerce.order.catalog.StockDeductionService;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.point.PointService;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.wallet.WalletService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 쿠폰 주문의 줄 단위 취소 사가(#509). 계산 자체는 {@link LineCancelCalculatorTest} 가 보고, 여기서는 그 결과가
 * 환불 · 카드 취소 · 재고 · 이벤트로 제대로 이어지는지 본다.
 *
 * <p>예: 상품 A 10,000 × 2, B 10,000, C 10,000 에 3,000원 쿠폰(문턱 30,000, 플랫폼 60% 부담).
 * 안분 1,500 · 750 · 750, 플랫폼 몫 900 · 450 · 450, 고객은 카드로 37,000원을 냈다.
 */
class CouponLineCancelServiceTest {

    private OrderRepository orderRepository;
    private PaymentService paymentService;
    private PointService pointService;
    private WalletService walletService;
    private StockDeductionService stockDeductionService;
    private ApplicationEventPublisher events;
    private CancelTx cancelTx;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        paymentService = mock(PaymentService.class);
        pointService = mock(PointService.class);
        walletService = mock(WalletService.class);
        stockDeductionService = mock(StockDeductionService.class);
        events = mock(ApplicationEventPublisher.class);
        cancelTx = new CancelTx(orderRepository, paymentService, pointService, walletService,
                stockDeductionService, events);
    }

    private CancelService service(String policy) {
        return new CancelService(cancelTx, paymentService, policy);
    }

    private Order paidCouponOrder() {
        OrderItem a = OrderItem.of(100L, "A", 10_000, 2, 7L);
        OrderItem b = OrderItem.of(200L, "B", 10_000, 1, 7L);
        OrderItem c = OrderItem.of(300L, "C", 10_000, 1, 7L);
        ReflectionTestUtils.setField(a, "id", 1L);
        ReflectionTestUtils.setField(b, "id", 2L);
        ReflectionTestUtils.setField(c, "id", 3L);
        Order order = Order.create(1L, List.of(a, b, c), new CouponTerms("SHARED3000", 3_000, 30_000, 6_000));
        order.startPayment();
        order.markPaid();
        when(orderRepository.findByOrderNo(order.getOrderNo())).thenReturn(Optional.of(order));
        return order;
    }

    private void cardBalance(Order order, long balance) {
        when(pointService.refundableAmount(order.getOrderNo())).thenReturn(0L);
        when(walletService.refundableAmount(order.getOrderNo())).thenReturn(0L);
        when(paymentService.cardBalance(order.getOrderNo())).thenReturn(balance);
    }

    @Test
    @DisplayName("쿠폰 주문 생성: 결제액 = 40,000 - 3,000, 줄마다 할인과 플랫폼 몫이 적힌다")
    void couponOrderSnapshotsAllocationAndFunding() {
        Order order = paidCouponOrder();

        assertThat(order.getTotalAmount()).isEqualTo(37_000);
        assertThat(order.getItems()).extracting(OrderItem::getCouponDiscount).containsExactly(1_500L, 750L, 750L);
        assertThat(order.getItems()).extracting(OrderItem::getPlatformFundedDiscount)
                .containsExactly(900L, 450L, 450L);
        assertThat(order.platformSubsidy()).isEqualTo(1_800);
        assertThat(order.getSellerId()).isEqualTo(7L);
    }

    @Test
    @DisplayName("줄 취소: 그 줄의 안분 후 결제액(9,250)만 카드에서 돌려주고, 그 줄 재고만 되돌리고, 남은 부담분을 알린다")
    void lineCancelRefundsRestoresAndPublishes() {
        Order order = paidCouponOrder();
        cardBalance(order, 37_000);

        CancelResult result = service("keep").cancelLine(order.getOrderNo(), 2L, "고객변심", 1L);

        verify(paymentService).cancelByOrderNo(order.getOrderNo(), Money.krw(9_250), "고객변심");
        verify(stockDeductionService).restore(200L, 1);
        verify(stockDeductionService, never()).restore(100L, 2);
        verify(events).publishEvent(new OrderCouponSubsidyChangedEvent(order.getOrderNo(), 7L, 1, 1_350L));
        assertThat(result.fullyCanceled()).isFalse();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(order.getItems().get(1).isCanceled()).isTrue();
    }

    @Test
    @DisplayName("회수 정책: 문턱이 깨지는 두 번째 줄 취소는 남은 할인(1,500)을 빼고 돌려주며 부담분은 0으로 알린다")
    void clawbackPolicyVoidsTheCoupon() {
        Order order = paidCouponOrder();
        cardBalance(order, 37_000);
        service("clawback").cancelLine(order.getOrderNo(), 2L, "변심", 1L);   // 남은 30,000 = 문턱, 유지
        cardBalance(order, 37_000 - 9_250);

        service("clawback").cancelLine(order.getOrderNo(), 3L, "변심", 1L);   // 남은 20,000 < 30,000

        verify(paymentService).cancelByOrderNo(order.getOrderNo(), Money.krw(9_250 - 1_500), "변심");
        verify(events).publishEvent(new OrderCouponSubsidyChangedEvent(order.getOrderNo(), 7L, 2, 0L));
        assertThat(order.isCouponVoided()).isTrue();
        assertThat(order.remainingPaid()).isEqualTo(20_000);   // 남은 A 는 정가로 산 것이 된다
    }

    @Test
    @DisplayName("쿠폰 주문의 금액 단위 부분 취소는 거절한다 — 어느 줄인지 몰라 환불액도 정산 몫도 정할 수 없다")
    void amountPartialCancelIsRejectedOnCouponOrder() {
        Order order = paidCouponOrder();
        cardBalance(order, 37_000);

        assertThatThrownBy(() -> service("keep").cancel(order.getOrderNo(), 5_000, "변심", 1L))
                .isInstanceOf(OrderException.class)
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("LINE_CANCEL_ONLY"));
        verify(paymentService, never()).cancelByOrderNo(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("쿠폰 주문도 금액 단위 전액 취소는 된다")
    void amountFullCancelStillWorksOnCouponOrder() {
        Order order = paidCouponOrder();
        cardBalance(order, 37_000);

        CancelResult result = service("keep").cancel(order.getOrderNo(), 37_000, "변심", 1L);

        assertThat(result.fullyCanceled()).isTrue();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELED);
    }

    @Test
    @DisplayName("남은 줄 금액과 환불 가능 잔액이 다르면 줄 취소를 거절한다 — 계산이 실제로 남은 돈과 맞지 않는다")
    void lineCancelRejectsWhenBalancesDisagree() {
        Order order = paidCouponOrder();
        cardBalance(order, 30_000);   // 37,000 이어야 한다

        assertThatThrownBy(() -> service("keep").cancelLine(order.getOrderNo(), 2L, "변심", 1L))
                .isInstanceOf(OrderException.class)
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("CANCEL_STATE_MISMATCH"));
        verify(paymentService, never()).cancelByOrderNo(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("마지막 줄 취소는 주문 전체 취소가 되고, 앞서 취소한 줄의 재고는 두 번 되돌리지 않는다")
    void lastLineCancelClosesOrderWithoutDoubleRestock() {
        Order order = paidCouponOrder();
        cardBalance(order, 37_000);
        service("keep").cancelLine(order.getOrderNo(), 2L, "변심", 1L);
        cardBalance(order, 37_000 - 9_250);
        service("keep").cancelLine(order.getOrderNo(), 3L, "변심", 1L);
        cardBalance(order, 37_000 - 9_250 - 9_250);

        CancelResult result = service("keep").cancelLine(order.getOrderNo(), 1L, "변심", 1L);

        assertThat(result.fullyCanceled()).isTrue();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELED);
        verify(stockDeductionService).restore(100L, 2);
        verify(stockDeductionService).restore(200L, 1);   // 한 번만
        verify(stockDeductionService).restore(300L, 1);   // 한 번만
    }

    @Test
    @DisplayName("겹친 줄 취소: 앞 요청이 진행 중이면 뒤 요청은 카드 취소 전에 거절되고, 앞 요청이 끝나면 받는다")
    void overlappingLineCancelIsRejectedBeforeCardCancel() {
        Order order = paidCouponOrder();
        cardBalance(order, 37_000);
        var keep = LineCancelCalculator.BelowMinimumPolicy.KEEP;

        CancelTx.Plan planB = cancelTx.planLine(order.getOrderNo(), 2L, 1L, keep);
        assertThatThrownBy(() -> cancelTx.planLine(order.getOrderNo(), 3L, 1L, keep))
                .isInstanceOf(OrderException.class)
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("CANCEL_IN_PROGRESS"));

        cancelTx.settle(order.getOrderNo(), planB);   // 표식을 내린다
        cardBalance(order, 37_000 - 9_250);
        CancelTx.Plan planC = cancelTx.planLine(order.getOrderNo(), 3L, 1L, keep);
        assertThat(planC.line().refund()).isEqualTo(9_250);
    }

    @Test
    @DisplayName("표식이 임대 시간을 넘기면 넘겨받되, 앞 요청의 카드 취소가 이미 나갔다면 잔액 대조가 카드 취소 전에 멈춘다")
    void staleClaimIsTakenOverButBalanceCheckStopsStalePlan() {
        Order order = paidCouponOrder();
        cardBalance(order, 37_000);
        var keep = LineCancelCalculator.BelowMinimumPolicy.KEEP;
        cancelTx.planLine(order.getOrderNo(), 2L, 1L, keep);   // B 를 계획하고 카드 취소 뒤 앱이 죽었다고 본다
        ReflectionTestUtils.setField(order, "lineCancelStartedAt",
                java.time.Instant.now().minus(CancelTx.LINE_CANCEL_LEASE).minusSeconds(1));
        cardBalance(order, 37_000 - 9_250);   // 카드에서는 B 몫이 이미 빠졌다

        assertThatThrownBy(() -> cancelTx.planLine(order.getOrderNo(), 3L, 1L, keep))
                .isInstanceOf(OrderException.class)
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("CANCEL_STATE_MISMATCH"));
    }

    @Test
    @DisplayName("정산이 지금 상태로 다시 계산한 환불액이 계획과 다르면 상태를 바꾸지 않고 멈춘다(표식이 뚫렸을 때의 마지막 방어)")
    void settleStopsWhenRefundChangedSincePlan() {
        Order order = paidCouponOrder();
        cardBalance(order, 37_000);
        var clawback = LineCancelCalculator.BelowMinimumPolicy.CLAWBACK;
        CancelTx.Plan planC = cancelTx.planLine(order.getOrderNo(), 3L, 1L, clawback);   // 남은 30,000: 유지
        order.releaseLineCancel();
        CancelTx.Plan planB = cancelTx.planLine(order.getOrderNo(), 2L, 1L, clawback);
        cancelTx.settle(order.getOrderNo(), planB);

        // 지금 보면 C 를 빼면 남은 20,000 < 30,000 이라 회수해야 하고 환불액은 9,250 - 1,500
        assertThatThrownBy(() -> cancelTx.settle(order.getOrderNo(), planC))
                .isInstanceOf(OrderException.class)
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("CANCEL_STATE_MISMATCH"));
        assertThat(order.getItems().get(2).isCanceled()).isFalse();
        assertThat(order.isCouponVoided()).isFalse();
    }

    @Test
    @DisplayName("한 주문에 판매자를 섞을 수 없다")
    void rejectsMixedSellers() {
        assertThatThrownBy(() -> Order.create(1L, List.of(
                OrderItem.of(1L, "A", 1_000, 1, 7L), OrderItem.of(2L, "B", 1_000, 1, 8L))))
                .isInstanceOf(OrderException.class)
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("SELLER_MIXED"));
    }

    @Test
    @DisplayName("문턱 미달이거나 할인이 주문 금액 이상이면 쿠폰을 붙일 수 없다")
    void rejectsCouponBelowMinimumOrTooLarge() {
        assertThatThrownBy(() -> Order.create(1L, List.of(OrderItem.of(1L, "A", 10_000, 1)),
                new CouponTerms("X", 1_000, 30_000, 0)))
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("COUPON_MIN_ORDER_NOT_MET"));
        assertThatThrownBy(() -> Order.create(1L, List.of(OrderItem.of(1L, "A", 10_000, 1)),
                new CouponTerms("X", 10_000, 0, 0)))
                .satisfies(e -> assertThat(((OrderException) e).code()).isEqualTo("COUPON_EXCEEDS_ORDER"));
        verify(orderRepository, never()).findById(anyLong());
    }
}
