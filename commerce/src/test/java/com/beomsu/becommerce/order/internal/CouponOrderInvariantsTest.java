package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.order.internal.LineCancelCalculator.BelowMinimumPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #509 에 측정 전에 적어 둔 채택 기준을 그대로 검사한다.
 *
 * <p>무작위 주문 10,000건(줄 1~6개, 단가 1~500,000원, 수량 1~3, 쿠폰액 · 문턱 · 플랫폼 부담 비율 무작위)을 실제
 * {@link Order} 애그리거트로 만들고, 줄을 무작위 순서로 끝까지 취소한다. 할인 회수 정책에서 거절된 줄은 건너뛰고,
 * 끝내 남은 줄은 전체 취소로 닫는다. 아래 위반이 모두 0 이어야 한다.
 * <ol>
 *   <li>줄마다 플랫폼 몫 + 판매자 몫 = 줄 할인, 두 몫 모두 0 이상
 *   <li>주문마다 줄 할인 합 = 쿠폰액, 줄마다 할인 ≤ 줄 금액, 결제액 = 소계 합 - 쿠폰액
 *   <li>환불 누적이 결제액을 넘지 않고, 모든 줄을 취소하면 환불 합 = 결제액
 *   <li>플랫폼 100% 부담 쿠폰에서 판매자 정산 기준액(고객 결제 + 플랫폼 부담분) = 쿠폰이 없을 때(소계 합)
 *   <li>할인 회수 정책에서 환불이 음수가 되는 취소는 거절되고 상태가 바뀌지 않음
 * </ol>
 * 여기에 정산 쪽 불변식 하나를 더 본다: 취소가 진행되는 매 순간 판매자 정산 기준액은 남은 줄의 판매자 매출
 * (소계 - 판매자 부담 할인, 회수됐으면 소계)과 같다.
 */
class CouponOrderInvariantsTest {

    private static final int ORDERS = 10_000;

    @ParameterizedTest
    @EnumSource(BelowMinimumPolicy.class)
    @DisplayName("무작위 쿠폰 주문 10,000건을 줄 단위로 끝까지 취소해도 #509 의 불변식 위반이 0건이다")
    void invariantsHoldOnRandomOrders(BelowMinimumPolicy policy) {
        Random random = new Random(509L + policy.ordinal());
        int violations = 0;
        int rejected = 0;
        int voided = 0;
        int closedByFullCancel = 0;
        List<String> samples = new ArrayList<>();

        for (int t = 0; t < ORDERS; t++) {
            int n = 1 + random.nextInt(6);
            List<OrderItem> items = new ArrayList<>();
            long gross = 0;
            for (int i = 0; i < n; i++) {
                long price = 1 + random.nextInt(500_000);
                int qty = 1 + random.nextInt(3);
                OrderItem item = OrderItem.of(1000L + i, "상품" + i, price, qty, 7L);
                ReflectionTestUtils.setField(item, "id", (long) (i + 1));
                items.add(item);
                gross += price * qty;
            }
            if (gross < 2) {
                continue;   // 할인 1원도 결제액보다 작아야 하므로 소계 1원짜리 주문은 쿠폰을 못 쓴다
            }
            long discount = 1 + (long) (random.nextDouble() * (gross - 1));     // 1 ~ gross-1
            long minOrder = (long) (random.nextDouble() * (gross + 1));          // 0 ~ gross
            int bps = switch (random.nextInt(4)) {
                case 0 -> 10_000;
                case 1 -> 0;
                default -> random.nextInt(10_001);
            };
            Order order = Order.create(1L, items, new CouponTerms("C", discount, minOrder, bps));
            long paid = order.getTotalAmount();

            // 2. 주문 불변식
            long discountSum = 0;
            for (OrderItem i : order.getItems()) {
                discountSum += i.getCouponDiscount();
                // 1. 줄 불변식
                if (i.getPlatformFundedDiscount() < 0 || i.sellerFundedDiscount() < 0
                        || i.getPlatformFundedDiscount() + i.sellerFundedDiscount() != i.getCouponDiscount()
                        || i.getCouponDiscount() > i.subtotal()) {
                    violations++;
                    note(samples, "줄 불변식 t=" + t);
                }
            }
            if (discountSum != discount || paid != gross - discount) {
                violations++;
                note(samples, "주문 불변식 t=" + t);
            }
            // 4. 플랫폼 전액 부담이면 판매자 기준액 = 소계 합
            if (bps == 10_000 && paid + order.platformSubsidy() != gross) {
                violations++;
                note(samples, "플랫폼 전액 부담 기준액 t=" + t);
            }

            List<Long> ids = new ArrayList<>();
            order.getItems().forEach(i -> ids.add(i.getId()));
            Collections.shuffle(ids, random);
            long refunded = 0;
            for (long id : ids) {
                LineCancelCalculator.Outcome outcome;
                try {
                    outcome = order.previewLineCancel(id, policy);
                } catch (OrderException e) {
                    if (!"COUPON_REFUND_NEGATIVE".equals(e.code())) {
                        throw e;
                    }
                    // 5. 거절이면 상태가 그대로여야 한다
                    rejected++;
                    if (policy != BelowMinimumPolicy.CLAWBACK) {
                        violations++;
                        note(samples, "유지 정책에서 거절 t=" + t);
                    }
                    continue;
                }
                if (outcome.refund() < 0) {
                    violations++;
                    note(samples, "음수 환불 t=" + t);
                }
                order.applyLineCancel(id, outcome);
                refunded += outcome.refund();
                if (outcome.voidsCoupon()) {
                    voided++;
                }
                // 남은 돈 = 결제액 - 환불 누적 = 남은 줄이 낸 금액(줄 취소 계획의 잔액 대조와 같은 식)
                if (paid - refunded != order.remainingPaid()) {
                    violations++;
                    note(samples, "잔액 대조 t=" + t);
                }
                if (outcome.platformSubsidyAfter() != order.platformSubsidy()) {
                    violations++;
                    note(samples, "부담분 계산 불일치 t=" + t);
                }
                // 정산 기준액 = 고객이 남겨 둔 돈 + 플랫폼 부담분 = 남은 줄의 판매자 매출
                long sellerRevenue = 0;
                for (OrderItem i : order.getItems()) {
                    if (!i.isCanceled()) {
                        sellerRevenue += i.subtotal() - (order.isCouponVoided() ? 0 : i.sellerFundedDiscount());
                    }
                }
                if (order.remainingPaid() + order.platformSubsidy() != sellerRevenue) {
                    violations++;
                    note(samples, "판매자 기준액 t=" + t);
                }
                // 3. 환불 누적 ≤ 결제액
                if (refunded > paid) {
                    violations++;
                    note(samples, "과환불 t=" + t);
                }
            }
            boolean anyLeft = order.getItems().stream().anyMatch(i -> !i.isCanceled());
            if (anyLeft) {
                // 거절된 줄만 남았다 — 전체 취소(금액 단위)로 남은 돈을 모두 돌려준다
                closedByFullCancel++;
                refunded += order.remainingPaid();
            }
            if (refunded != paid) {
                violations++;
                note(samples, "환불 합 != 결제액 t=" + t);
            }
        }

        System.out.printf("[#509 불변식] 정책=%s 주문=%d 위반=%d 거절된 줄 취소=%d 할인 회수=%d 전체 취소로 닫음=%d%n",
                policy, ORDERS, violations, rejected, voided, closedByFullCancel);
        assertThat(samples).as("위반 예시").isEmpty();
        assertThat(violations).isZero();
    }

    private static void note(List<String> samples, String s) {
        if (samples.size() < 5) {
            samples.add(s);
        }
    }
}
