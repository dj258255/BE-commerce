package com.beomsu.becommerce.order.internal;

import java.util.List;

/**
 * 줄 단위 취소의 환불액과 남는 쿠폰 몫을 계산한다(ADR-089). 상태를 바꾸지 않는 순수 함수다.
 *
 * <p>환불은 그 줄에 <b>주문 시점에 안분해 둔 할인</b>을 뺀 금액이다. 취소하는 날 쿠폰을 다시 적용해
 * 계산하지 않는다. 다시 계산하면 그사이 바뀐 쿠폰 설정이 과거 거래에 섞이고, 그 오류는 부분 취소에서만
 * 드러난다.
 *
 * <p>정해야 할 것은 하나다. 취소 뒤 남은 상품 합계가 쿠폰 문턱보다 낮아질 때 남은 줄의 할인을 어떻게 볼까.
 * <ul>
 *   <li>{@link BelowMinimumPolicy#KEEP}(기본): 할인을 그대로 둔다. 환불 = 그 줄의 안분 후 결제액.
 *       환불이 낸 돈을 넘지 않고 음수가 되지 않는다. 대신 문턱을 채우려고 끼워 담은 상품만 취소하면
 *       할인을 대부분 지킨다(이 악용은 따로 막아야 한다).
 *   <li>{@link BelowMinimumPolicy#CLAWBACK}: 쿠폰이 깨진 것으로 보고 남은 줄의 할인을 환불에서 뺀다.
 *       환불이 음수가 되면 부분 취소를 거절한다(전체 취소는 된다). 남은 줄은 정가로 산 것이 되므로
 *       플랫폼 부담분도 0 이 된다.
 * </ul>
 */
public final class LineCancelCalculator {

    private LineCancelCalculator() {
    }

    /** 쿠폰 문턱 아래로 떨어지는 줄 취소의 처리 방식. */
    public enum BelowMinimumPolicy {
        KEEP, CLAWBACK
    }

    /**
     * 계산에 쓰는 줄 하나.
     *
     * @param subtotal       단가 × 수량
     * @param discount       이 줄에 안분된 할인
     * @param platformFunded 그중 플랫폼 부담분
     * @param canceled       이미 취소된 줄인가
     */
    public record Line(long subtotal, long discount, long platformFunded, boolean canceled) {
    }

    /**
     * @param refund               이번에 돌려줄 금액(0 이상)
     * @param voidsCoupon          이 취소로 쿠폰 할인을 회수하나(CLAWBACK 에서 문턱이 깨질 때)
     * @param platformSubsidyAfter 취소 뒤 남은 줄의 플랫폼 부담분 합계
     * @param lastLine             남은 마지막 줄이라 주문 전체가 취소되나
     */
    public record Outcome(long refund, boolean voidsCoupon, long platformSubsidyAfter, boolean lastLine) {
    }

    /**
     * @param lines          주문의 모든 줄(취소된 줄 포함, 주문 순서)
     * @param target         취소할 줄의 위치
     * @param minOrderAmount 주문 시점 쿠폰 문턱(쿠폰이 없으면 0)
     * @param couponVoided   앞선 취소로 이미 할인을 회수했나
     * @param policy         문턱 아래로 떨어질 때의 처리
     */
    public static Outcome cancel(List<Line> lines, int target, long minOrderAmount,
                                 boolean couponVoided, BelowMinimumPolicy policy) {
        if (target < 0 || target >= lines.size()) {
            throw new OrderException("INVALID_REQUEST", "취소할 줄이 주문에 없습니다: " + target);
        }
        Line t = lines.get(target);
        if (t.canceled()) {
            throw new OrderException("LINE_ALREADY_CANCELED", "이미 취소된 줄입니다.");
        }
        long remainingSubtotal = 0;
        long remainingDiscount = 0;
        long remainingPlatform = 0;
        boolean anyRemaining = false;
        for (int i = 0; i < lines.size(); i++) {
            Line l = lines.get(i);
            if (i == target || l.canceled()) {
                continue;
            }
            anyRemaining = true;
            remainingSubtotal = Math.addExact(remainingSubtotal, l.subtotal());
            remainingDiscount = Math.addExact(remainingDiscount, l.discount());
            remainingPlatform = Math.addExact(remainingPlatform, l.platformFunded());
        }

        // 회수된 쿠폰이면 남은 줄은 이미 정가로 낸 것이다(앞선 취소의 환불에서 할인을 뺐다).
        long targetPaid = t.subtotal() - (couponVoided ? 0 : t.discount());
        if (!anyRemaining) {
            return new Outcome(targetPaid, false, 0, true);
        }
        boolean breaksMinimum = !couponVoided && minOrderAmount > 0 && remainingSubtotal < minOrderAmount;
        if (breaksMinimum && policy == BelowMinimumPolicy.CLAWBACK) {
            long refund = targetPaid - remainingDiscount;
            if (refund < 0) {
                throw new OrderException("COUPON_REFUND_NEGATIVE",
                        "남은 상품이 쿠폰 조건을 채우지 못해 돌려드릴 금액이 없습니다(%d원 부족). 주문 전체를 취소해 주세요."
                                .formatted(-refund));
            }
            return new Outcome(refund, true, 0, false);
        }
        return new Outcome(targetPaid, false, couponVoided ? 0 : remainingPlatform, false);
    }
}
