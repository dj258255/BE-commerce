package com.beomsu.becommerce.order.internal;

/**
 * 줄 할인을 플랫폼 몫과 판매자 몫으로 나눈다(ADR-089).
 *
 * <p>같은 할인이라도 누가 냈느냐에 따라 판매자 지급액이 다르다. 플랫폼 몫은 고객이 내지 않았지만
 * 판매자가 받아야 할 돈이고, 판매자 몫은 판매자 매출에서 빠진다. 그래서 합계가 아니라 줄마다 나눠 적는다.
 *
 * <p><b>끝전은 플랫폼이 진다.</b> 판매자 몫을 원 단위로 내림하고 나머지를 플랫폼 몫으로 둔다.
 * 부담 비율을 정한 쪽이 플랫폼이니 그 비율이 만든 1원 미만의 끝전도 플랫폼 장부에 남긴다.
 * 줄마다 나누므로 두 몫은 늘 0 이상이고 합은 정확히 줄 할인이다.
 */
public final class CouponFunding {

    /** 부담 비율의 분모(bp). 10000 = 플랫폼 전액. */
    public static final int FULL_BPS = 10_000;

    private CouponFunding() {
    }

    /**
     * @param lineDiscount     이 줄에 안분된 할인(0 이상)
     * @param platformShareBps 플랫폼 부담 비율(0 ~ 10000)
     * @return 플랫폼 몫. 판매자 몫은 {@code lineDiscount - 반환값}
     */
    public static long platformShare(long lineDiscount, int platformShareBps) {
        if (lineDiscount < 0) {
            throw new IllegalArgumentException("줄 할인은 음수일 수 없습니다: " + lineDiscount);
        }
        if (platformShareBps < 0 || platformShareBps > FULL_BPS) {
            throw new IllegalArgumentException("부담 비율은 0 ~ 10000 bp 입니다: " + platformShareBps);
        }
        long sellerShare = Math.multiplyExact(lineDiscount, (long) (FULL_BPS - platformShareBps)) / FULL_BPS;
        return lineDiscount - sellerShare;
    }
}
