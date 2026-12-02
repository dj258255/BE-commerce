package com.beomsu.becommerce.order.internal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CouponFundingTest {

    @Test
    @DisplayName("플랫폼 전액 부담이면 줄 할인 전부가 플랫폼 몫, 판매자 전액이면 0")
    void fullShares() {
        assertThat(CouponFunding.platformShare(1_500, 10_000)).isEqualTo(1_500);
        assertThat(CouponFunding.platformShare(1_500, 0)).isZero();
    }

    @Test
    @DisplayName("분담 쿠폰의 끝전은 플랫폼이 진다 — 판매자 몫을 내림하고 나머지를 플랫폼에")
    void remainderGoesToPlatform() {
        // 1,001원을 플랫폼 60% : 판매자 40% → 판매자 400.4 → 400, 플랫폼 601
        assertThat(CouponFunding.platformShare(1_001, 6_000)).isEqualTo(601);
        // 1원짜리 줄도 음수가 생기지 않는다 → 판매자 0.4 → 0, 플랫폼 1
        assertThat(CouponFunding.platformShare(1, 6_000)).isEqualTo(1);
    }

    @Test
    @DisplayName("비율이 0 ~ 10000 bp 밖이면 거절한다")
    void rejectsOutOfRangeShare() {
        assertThatThrownBy(() -> CouponFunding.platformShare(100, 10_001))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CouponFunding.platformShare(100, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
