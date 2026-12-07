package com.beomsu.becommerce.settlement.internal;

import com.beomsu.becommerce.order.OrderCouponSubsidyChangedEvent;
import com.beomsu.becommerce.order.OrderSettlementFacts;
import com.beomsu.becommerce.payment.PaymentCanceledEvent;
import com.beomsu.becommerce.seller.SellerPayoutGate;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 정산이 받는 이벤트 가운데 어느 쌍이 도착 순서에 기대는지 확인한다(#551, ADR-091 순서 의존 표).
 *
 * <p>정산을 Kafka 로 떼면 이벤트 종류마다 토픽이 달라 종류 사이의 순서는 보장되지 않는다. 그래서 "어떤 순서로 와도
 * 정지 상태가 같은가"를 쌍마다 따져야 한다. 승인 뒤에 오는 이벤트를 모든 순서로 실제 {@link SettlementService} 에 넣고
 * 정지 상태를 비교한다. 승인보다 먼저 온 이벤트는 예외 코드를 본다(보류 판정이 이 코드를 보고 고른다).
 */
class SettlementEventOrderTest {

    static final Instant APPROVED_AT = Instant.parse("2026-07-05T09:00:00Z");
    static final LocalDate APPROVAL_DATE = LocalDate.ofInstant(APPROVED_AT, SettlementService.SETTLEMENT_ZONE);
    static final LocalDate RELEASE_DATE = APPROVAL_DATE.plusDays(7);
    static final String ORDER = "order-1";
    static final long PAYMENT = 100L;

    final SettlementItemRepository items = mock(SettlementItemRepository.class);
    final OrderSettlementFacts facts = mock(OrderSettlementFacts.class);
    final SettlementService service = new SettlementService(items, mock(SettlementRepository.class),
            mock(SettlementAdjustmentRepository.class), new SimpleMeterRegistry(), new SellerPayoutGate(null) {
                @Override
                public Decision check(long sellerId) {
                    return new Decision(true, "테스트");
                }
            }, facts, 270L, 2, false, 20);

    record Ev(String name, Consumer<SettlementService> apply) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Ev partial(int seq, long balance) {
        return new Ev("부분취소" + seq, s -> s.reflectCancellation(
                new PaymentCanceledEvent(ORDER, PAYMENT, seq, 0, balance, false, APPROVED_AT)));
    }

    static Ev full(int seq) {
        return new Ev("전액취소" + seq, s -> s.reflectCancellation(
                new PaymentCanceledEvent(ORDER, PAYMENT, seq, 0, 0, true, APPROVED_AT)));
    }

    static Ev subsidy(int seq, long after) {
        return new Ev("쿠폰몫" + seq, s -> s.reflectCouponSubsidy(new OrderCouponSubsidyChangedEvent(ORDER, 1L, seq, after)));
    }

    static Ev release() {
        return new Ev("구매확정", s -> s.confirmSettlement(ORDER, RELEASE_DATE));
    }

    /** 정지 상태. CANCELED 면 금액과 쿠폰 몫은 지급에 쓰이지 않아 비교에서 뺀다. */
    record Final(SettlementItemStatus status, Long amount, Long subsidy, LocalDate settleDate) {
        static Final of(SettlementItem i) {
            if (i.getStatus() == SettlementItemStatus.CANCELED) {
                return new Final(i.getStatus(), null, null, null);
            }
            return new Final(i.getStatus(), i.getAmount(), i.getPlatformSubsidy(), i.getConfirmedDate());
        }
    }

    Final runInOrder(List<Ev> order) {
        SettlementItem item = SettlementItem.of(PAYMENT, ORDER, 10_000, APPROVAL_DATE, 1L, 2_000L, 0);
        when(items.findByPaymentId(anyLong())).thenReturn(Optional.of(item));
        when(items.findByOrderNo(anyString())).thenReturn(Optional.of(item));
        order.forEach(e -> e.apply().accept(service));
        return Final.of(item);
    }

    static <T> void permute(List<T> rest, List<T> acc, List<List<T>> out) {
        if (rest.isEmpty()) {
            out.add(List.copyOf(acc));
            return;
        }
        for (int i = 0; i < rest.size(); i++) {
            List<T> r = new ArrayList<>(rest);
            T t = r.remove(i);
            acc.add(t);
            permute(r, acc, out);
            acc.remove(acc.size() - 1);
        }
    }

    Set<Final> finalsOverAllOrders(List<Ev> events) {
        List<List<Ev>> orders = new ArrayList<>();
        permute(events, new ArrayList<>(), orders);
        Set<Final> finals = new HashSet<>();
        for (List<Ev> o : orders) {
            finals.add(runInOrder(o));
        }
        return finals;
    }

    @Test
    @DisplayName("승인 뒤 부분취소 둘 · 쿠폰 몫 둘 · 구매확정은 120가지 순서 모두 같은 정지 상태가 된다")
    void partialCancelsSubsidiesAndReleaseCommute() {
        Set<Final> finals = finalsOverAllOrders(List.of(partial(1, 7_000), partial(2, 4_000),
                subsidy(1, 1_000), subsidy(2, 500), release()));

        assertThat(finals).containsExactly(
                new Final(SettlementItemStatus.CONFIRMED, 4_000L, 500L, RELEASE_DATE));
    }

    @Test
    @DisplayName("전액취소가 끼면 24가지 순서 모두 CANCELED 로 끝난다")
    void fullCancelWinsInEveryOrder() {
        Set<Final> finals = finalsOverAllOrders(List.of(partial(1, 7_000), full(2), subsidy(1, 1_000), release()));

        assertThat(finals).containsExactly(new Final(SettlementItemStatus.CANCELED, null, null, null));
    }

    @Test
    @DisplayName("승인보다 먼저 온 세 종류는 모두 예외로 멈추지만 구매확정만 예외 코드가 다르다")
    void beforeApprovalAllThrowButCodesDiffer() {
        when(items.findByPaymentId(anyLong())).thenReturn(Optional.empty());
        when(items.findByOrderNo(anyString())).thenReturn(Optional.empty());

        String cancel = catchThrowableOfType(SettlementException.class, () -> partial(1, 7_000).apply().accept(service)).code();
        String sub = catchThrowableOfType(SettlementException.class, () -> subsidy(1, 1_000).apply().accept(service)).code();
        String rel = catchThrowableOfType(SettlementException.class, () -> release().apply().accept(service)).code();

        assertThat(cancel).isEqualTo("SETTLEMENT_ITEM_NOT_READY");
        assertThat(sub).isEqualTo("SETTLEMENT_ITEM_NOT_READY");
        // Kafka 보류 판정을 NOT_READY 하나로 짜면 구매확정은 보류되지 않고 오류 처리기로 간다
        assertThat(rel).isEqualTo("SETTLEMENT_ITEM_MISSING");
    }
}
