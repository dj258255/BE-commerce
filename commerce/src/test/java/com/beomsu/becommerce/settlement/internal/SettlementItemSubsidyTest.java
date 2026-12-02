package com.beomsu.becommerce.settlement.internal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 플랫폼 부담 쿠폰분의 순번 가드와 정산 뒤 회수(#510). */
class SettlementItemSubsidyTest {

    private static final LocalDate D = LocalDate.of(2031, 1, 6);

    private SettlementItem item() {
        return SettlementItem.of(1L, "o-1", 37_000, D, 7L, 3_000, 0);
    }

    @Test
    @DisplayName("지급 기준액 = 고객 결제액 + 플랫폼 부담분")
    void payoutBasisAddsSubsidy() {
        assertThat(item().payoutBasis()).isEqualTo(40_000);
    }

    @Test
    @DisplayName("정산 전: 절대값을 순번으로 가려 반영하고, 재배달과 옛 순번은 무시한다")
    void beforeSettlementAppliesAbsoluteBySeq() {
        SettlementItem item = item();
        item.applyPlatformSubsidy(2, 1_500);
        item.applyPlatformSubsidy(1, 2_250);   // 늦게 도착한 옛 순번
        item.applyPlatformSubsidy(2, 1_500);   // 재배달

        assertThat(item.getPlatformSubsidy()).isEqualTo(1_500);
        assertThat(item.getLastCouponSeq()).isEqualTo(2);
    }

    @Test
    @DisplayName("정산 뒤: 두 번 줄면 각각 새로 줄어든 만큼만 회수한다(750, 750). 재배달은 0")
    void afterSettlementTakesOnlyNewDecrease() {
        SettlementItem item = item();
        item.confirm(D);
        item.markSettled(10L);

        assertThat(item.takePostSettleSubsidyDecrease(1, 2_250)).isEqualTo(750);
        assertThat(item.takePostSettleSubsidyDecrease(1, 2_250)).isZero();
        assertThat(item.takePostSettleSubsidyDecrease(2, 1_500)).isEqualTo(750);
        assertThat(item.getPlatformSubsidy()).as("지급에 쓰인 값은 고치지 않는다").isEqualTo(3_000);
    }

    @Test
    @DisplayName("정산 뒤 순서가 뒤집혀 도착하면 뒤 순번이 한 번에 1,500 을 회수하고 옛 순번은 0")
    void afterSettlementOutOfOrder() {
        SettlementItem item = item();
        item.confirm(D);
        item.markSettled(10L);

        assertThat(item.takePostSettleSubsidyDecrease(2, 1_500)).isEqualTo(1_500);
        assertThat(item.takePostSettleSubsidyDecrease(1, 2_250)).isZero();
    }

    @Test
    @DisplayName("정산 상태와 메서드가 맞지 않으면 예외")
    void guardsStatus() {
        SettlementItem pending = item();
        assertThatThrownBy(() -> pending.takePostSettleSubsidyDecrease(1, 0)).isInstanceOf(IllegalStateException.class);
        SettlementItem settled = item();
        settled.confirm(D);
        settled.markSettled(10L);
        assertThatThrownBy(() -> settled.applyPlatformSubsidy(1, 0)).isInstanceOf(IllegalStateException.class);
    }
}
