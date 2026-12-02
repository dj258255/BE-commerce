package com.beomsu.becommerce.order;

/**
 * 줄 취소로 쿠폰의 플랫폼 부담분이 바뀌었다(ADR-089). 정산이 구독한다.
 *
 * <p>결제 취소 이벤트({@code PaymentCanceledEvent})는 카드 잔액만 안다. 플랫폼 부담분은 고객이 내지 않은 돈이라
 * 결제 쪽에는 흔적이 없고, 주문만 안다. 그래서 주문이 따로 알린다.
 *
 * <p>값은 변경분이 아니라 <b>변경 뒤 남은 부담분(절대값)</b>이다. 재배달돼도 같은 값이 된다. 두 이벤트는 서로 순서가
 * 보장되지 않으므로 {@code couponSeq} 로 옛 변경을 가린다(결제 취소의 {@code cancelSeq} 와 같은 방식).
 *
 * @param orderNo              주문 번호
 * @param sellerId             이 주문의 판매자
 * @param couponSeq            주문의 쿠폰 몫 변경 순번(1부터)
 * @param platformSubsidyAfter 변경 뒤 남은 줄의 플랫폼 부담분 합계
 */
public record OrderCouponSubsidyChangedEvent(String orderNo, long sellerId, int couponSeq,
                                             long platformSubsidyAfter) {
}
