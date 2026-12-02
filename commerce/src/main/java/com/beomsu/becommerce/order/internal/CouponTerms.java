package com.beomsu.becommerce.order.internal;

/**
 * 주문이 받은 쿠폰 조건의 스냅샷.
 *
 * <p>{@link Coupon} 은 "지금 발급할 수 있는 조건"이고 이것은 "이 주문이 받은 조건"이다. 환불과 정산은
 * 주문 당시의 거래 사실을 읽어야 해서, 취소하는 날 쿠폰 설정이 바뀌어도 이 값으로 계산한다.
 *
 * @param code             쿠폰 코드
 * @param discountAmount   정액 할인(원, 1 이상)
 * @param minOrderAmount   쿠폰 문턱(상품 합계 기준, 0 이상)
 * @param platformShareBps 플랫폼 부담 비율(0 ~ 10000 bp)
 */
public record CouponTerms(String code, long discountAmount, long minOrderAmount, int platformShareBps) {

    public CouponTerms {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("쿠폰 코드가 비었습니다.");
        }
        if (discountAmount <= 0) {
            throw new IllegalArgumentException("할인액은 1 이상이어야 합니다: " + discountAmount);
        }
        if (minOrderAmount < 0) {
            throw new IllegalArgumentException("쿠폰 문턱은 음수일 수 없습니다: " + minOrderAmount);
        }
        if (platformShareBps < 0 || platformShareBps > CouponFunding.FULL_BPS) {
            throw new IllegalArgumentException("부담 비율은 0 ~ 10000 bp 입니다: " + platformShareBps);
        }
    }
}
