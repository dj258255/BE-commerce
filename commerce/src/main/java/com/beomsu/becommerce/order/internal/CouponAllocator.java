package com.beomsu.becommerce.order.internal;

/**
 * 쿠폰 안분기 — 주문 단위 쿠폰 할인액을 라인별로 배분한다(정산 금액 배분).
 *
 * <p>라인 배분액 = 쿠폰액 × (라인금액 / 주문합계). 먼저 원 단위로 내림하고, 내림으로 모자란 끝전은
 * <b>내림으로 버린 소수 부분이 큰 라인부터</b> 1원씩 보탠다(최대 나머지 방식). 소수 부분이 같으면
 * 뒤쪽 라인이 먼저 받는다.
 *
 * <p>불변식 둘:
 * <ul>
 *   <li><b>sum(라인 배분액) == 쿠폰액</b>. 정산과 환불이 줄 단위로 돈을 나누므로 1원이라도 어긋나면
 *       어느 쪽 장부에도 설명되지 않는 돈이 남는다.
 *   <li><b>0 ≤ 라인 배분액 ≤ 라인금액</b>(쿠폰액이 주문합계 이하일 때). 각 라인은 정확한 비율 값의
 *       올림을 넘지 않고, 라인금액은 정수라 그 올림보다 작지 않다.
 * </ul>
 *
 * <p>예전에는 끝전을 전부 마지막 라인에 몰아줬다. 끝전은 최대 (라인 수 - 1)원이라 마지막 라인이 작으면
 * 라인금액을 넘었다. 쿠폰 2원을 1원짜리 세 라인에 나누면 {@code [0, 0, 2]} 가 되어 마지막 라인의
 * 실결제가 -1원이 됐다(#508).
 */
public final class CouponAllocator {

    private CouponAllocator() {
    }

    /**
     * 쿠폰액을 라인 금액 비율로 안분한다.
     *
     * @param couponAmount 배분할 쿠폰(할인) 총액(주문합계 이하)
     * @param lineAmounts  라인별 금액(모두 0 이상, 합계 &gt; 0)
     * @return 라인별 배분액(합계는 정확히 couponAmount, 각 값은 0 이상 라인금액 이하)
     */
    public static long[] allocate(long couponAmount, long[] lineAmounts) {
        if (couponAmount < 0) {
            throw new IllegalArgumentException("쿠폰액은 음수일 수 없습니다: " + couponAmount);
        }
        if (lineAmounts == null || lineAmounts.length == 0) {
            throw new IllegalArgumentException("라인이 비어 있습니다.");
        }
        long total = 0;
        for (long line : lineAmounts) {
            if (line < 0) {
                throw new IllegalArgumentException("라인 금액은 음수일 수 없습니다: " + line);
            }
            total = Math.addExact(total, line);
        }
        if (total == 0) {
            throw new IllegalArgumentException("라인 금액 합계가 0이면 비율 배분할 수 없습니다.");
        }
        if (couponAmount > total) {
            throw new IllegalArgumentException(
                    "쿠폰액이 주문합계를 넘습니다: 쿠폰 %d, 합계 %d".formatted(couponAmount, total));
        }

        int n = lineAmounts.length;
        long[] result = new long[n];
        long[] remainder = new long[n];   // 내림으로 버린 부분(분모 total 기준 분자)
        long allocated = 0;
        for (int i = 0; i < n; i++) {
            // 곱 오버플로는 Math.multiplyExact로 방어한다.
            long product = Math.multiplyExact(couponAmount, lineAmounts[i]);
            result[i] = product / total;
            remainder[i] = product % total;
            allocated += result[i];
        }
        long left = couponAmount - allocated;   // 0 이상 n-1 이하
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        // 버린 부분이 큰 라인부터, 같으면 뒤쪽 라인부터 1원씩
        java.util.Arrays.sort(order, (a, b) -> remainder[a] != remainder[b]
                ? Long.compare(remainder[b], remainder[a])
                : Integer.compare(b, a));
        for (int k = 0; k < left; k++) {
            result[order[k]] += 1;
        }
        return result;
    }
}
