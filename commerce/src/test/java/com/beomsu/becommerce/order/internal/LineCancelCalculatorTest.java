package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.order.internal.LineCancelCalculator.BelowMinimumPolicy;
import com.beomsu.becommerce.order.internal.LineCancelCalculator.Line;
import com.beomsu.becommerce.order.internal.LineCancelCalculator.Outcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 예: 20,000 · 10,000 · 10,000 세 줄에 3,000원 쿠폰(문턱 30,000, 플랫폼 전액 부담).
 * 안분 1,500 · 750 · 750, 고객은 37,000원을 냈다.
 */
class LineCancelCalculatorTest {

    private static List<Line> lines(boolean... canceled) {
        return List.of(
                new Line(20_000, 1_500, 1_500, canceled.length > 0 && canceled[0]),
                new Line(10_000, 750, 750, canceled.length > 1 && canceled[1]),
                new Line(10_000, 750, 750, canceled.length > 2 && canceled[2]));
    }

    @Test
    @DisplayName("문턱을 지키는 취소: 환불 = 그 줄의 안분 후 결제액(10,000 - 750)")
    void refundIsTheAllocatedPaidAmount() {
        Outcome o = LineCancelCalculator.cancel(lines(), 1, 30_000, false, BelowMinimumPolicy.KEEP);

        assertThat(o.refund()).isEqualTo(9_250);
        assertThat(o.voidsCoupon()).isFalse();
        assertThat(o.platformSubsidyAfter()).isEqualTo(2_250);   // 남은 두 줄 1,500 + 750
        assertThat(o.lastLine()).isFalse();
    }

    @Test
    @DisplayName("유지 정책: 남은 합계가 문턱(30,000) 아래인 20,000이 돼도 할인을 그대로 둔다")
    void keepPolicyKeepsTheDiscountBelowMinimum() {
        Outcome o = LineCancelCalculator.cancel(lines(false, true, false), 2, 30_000, false,
                BelowMinimumPolicy.KEEP);

        assertThat(o.refund()).isEqualTo(9_250);
        assertThat(o.voidsCoupon()).isFalse();
        assertThat(o.platformSubsidyAfter()).isEqualTo(1_500);
    }

    @Test
    @DisplayName("회수 정책: 문턱이 깨지면 남은 줄의 할인(1,500)을 환불에서 빼고 플랫폼 부담분은 0이 된다")
    void clawbackPolicyTakesBackTheRemainingDiscount() {
        Outcome o = LineCancelCalculator.cancel(lines(false, true, false), 2, 30_000, false,
                BelowMinimumPolicy.CLAWBACK);

        assertThat(o.refund()).isEqualTo(9_250 - 1_500);
        assertThat(o.voidsCoupon()).isTrue();
        assertThat(o.platformSubsidyAfter()).isZero();
    }

    @Test
    @DisplayName("회수 정책에서 환불이 음수면 거절한다 — 고객에게 돈을 더 받을 수는 없다")
    void clawbackRejectsNegativeRefund() {
        // 큰 할인을 받은 줄 하나와 작은 줄 하나. 작은 줄을 빼면 문턱이 깨지고, 남은 줄 할인이 작은 줄 결제액보다 크다
        List<Line> l = List.of(new Line(30_000, 2_900, 2_900, false), new Line(1_000, 100, 100, false));

        assertThatThrownBy(() -> LineCancelCalculator.cancel(l, 1, 30_500, false, BelowMinimumPolicy.CLAWBACK))
                .isInstanceOf(OrderException.class)
                .hasMessageContaining("2000원 부족");
    }

    @Test
    @DisplayName("할인을 이미 회수한 주문의 줄은 정가로 돌려준다")
    void voidedCouponRefundsFullPrice() {
        Outcome o = LineCancelCalculator.cancel(lines(false, true, false), 0, 30_000, true,
                BelowMinimumPolicy.CLAWBACK);

        assertThat(o.refund()).isEqualTo(20_000);
        assertThat(o.platformSubsidyAfter()).isZero();
    }

    @Test
    @DisplayName("마지막 남은 줄이면 주문 전체 취소이고 문턱 판단을 하지 않는다")
    void lastLineClosesTheOrder() {
        Outcome o = LineCancelCalculator.cancel(lines(true, true, false), 2, 30_000, false,
                BelowMinimumPolicy.CLAWBACK);

        assertThat(o.refund()).isEqualTo(9_250);
        assertThat(o.lastLine()).isTrue();
    }

    @Test
    @DisplayName("이미 취소된 줄은 다시 취소할 수 없다")
    void rejectsAlreadyCanceledLine() {
        assertThatThrownBy(() -> LineCancelCalculator.cancel(lines(false, true, false), 1, 30_000, false,
                BelowMinimumPolicy.KEEP))
                .isInstanceOf(OrderException.class);
    }
}
