package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.order.internal.CouponAllocator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CouponAllocatorTest {

    private static long sum(long[] a) {
        long s = 0;
        for (long v : a) {
            s += v;
        }
        return s;
    }

    @Test
    @DisplayName("비율 배분: 라인 금액 비례로 나누고 합계는 쿠폰액과 정확히 일치")
    void allocatesProportionally() {
        // 쿠폰 1,000을 라인 6,000/4,000에 배분 → 600 / 400
        long[] result = CouponAllocator.allocate(1_000, new long[]{6_000, 4_000});

        assertThat(result).containsExactly(600, 400);
        assertThat(sum(result)).isEqualTo(1_000); // 불변식
    }

    @Test
    @DisplayName("버린 부분이 모두 같으면 끝전은 뒤쪽 라인이 받고 1원 오차도 없다")
    void remainderGoesToLastLine() {
        // 쿠폰 1,000을 3등분(3,000/3,000/3,000): 각 333, 합 999 → 마지막 라인 +1 = 334
        long[] result = CouponAllocator.allocate(1_000, new long[]{3_000, 3_000, 3_000});

        assertThat(result).containsExactly(333, 333, 334);
        assertThat(sum(result)).isEqualTo(1_000); // 끝전 포함 합계 불변식
    }

    @Test
    @DisplayName("불균등한 라인에서도 합계 불변식 유지")
    void unevenLinesStillSumExactly() {
        // 쿠폰 999를 라인 7,777/1,111/1,112 에 배분해도 합계는 정확히 999
        long[] result = CouponAllocator.allocate(999, new long[]{7_777, 1_111, 1_112});

        assertThat(sum(result)).isEqualTo(999);
        // 정확한 값 776.9223 / 110.9889 / 111.0888 → 내림 776/110/111(합 997), 끝전 2원은 버린 부분이 큰 둘째·첫째 라인
        assertThat(result).containsExactly(777, 111, 111);
    }

    @Test
    @DisplayName("#508 회귀: 쿠폰 2원을 1원짜리 세 라인에 나눠도 어느 라인도 자기 금액을 넘지 않는다")
    void neverAllocatesMoreThanTheLine() {
        // 예전에는 끝전을 마지막 라인에 몰아 [0, 0, 2] — 마지막 라인 실결제 -1원
        long[] result = CouponAllocator.allocate(2, new long[]{1, 1, 1});

        assertThat(result).containsExactly(0, 1, 1);
    }

    @Test
    @DisplayName("쿠폰액이 주문합계를 넘으면 거절한다 — 실결제가 음수인 주문은 만들 수 없다")
    void rejectsCouponLargerThanTotal() {
        assertThatThrownBy(() -> CouponAllocator.allocate(1_001, new long[]{600, 400}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("속성: 무작위 주문 10,000건에서 합계 = 쿠폰액, 0 ≤ 라인 배분액 ≤ 라인금액")
    void propertyHoldsOnRandomOrders() {
        java.util.Random random = new java.util.Random(508);
        for (int t = 0; t < 10_000; t++) {
            int n = 1 + random.nextInt(6);
            long[] lines = new long[n];
            long total = 0;
            for (int i = 0; i < n; i++) {
                lines[i] = random.nextInt(4) == 0 ? 1 + random.nextInt(3) : 1 + random.nextInt(500_000);
                total += lines[i];
            }
            long coupon = (long) (random.nextDouble() * (total + 1));

            long[] result = CouponAllocator.allocate(coupon, lines);

            assertThat(sum(result)).as("합계 t=%d", t).isEqualTo(coupon);
            for (int i = 0; i < n; i++) {
                assertThat(result[i]).as("라인 %d t=%d", i, t).isBetween(0L, lines[i]);
            }
        }
    }
}
