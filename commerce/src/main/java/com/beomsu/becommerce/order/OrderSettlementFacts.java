package com.beomsu.becommerce.order;

import com.beomsu.becommerce.order.internal.OrderRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * 정산이 주문에서 읽어야 하는 사실(ADR-089) — 누가 팔았고, 플랫폼이 얼마를 대신 냈나.
 *
 * <p>결제 승인 이벤트는 카드 금액만 싣는다(Zero-Payload). 판매자와 플랫폼 부담분은 주문의 사실이라 정산이 승인
 * 이벤트를 받을 때 여기서 읽는다. 승인 이벤트는 주문이 확정된 트랜잭션이 커밋된 뒤 배달되므로, 그때 주문 행은
 * 이미 있다.
 */
@Service
public class OrderSettlementFacts {

    private final OrderRepository orderRepository;

    OrderSettlementFacts(OrderRepository orderRepository) {
        this.orderRepository = orderRepository;
    }

    /** 주문이 없으면 비어 있다. */
    @Transactional(readOnly = true)
    public Optional<Basis> basisOf(String orderNo) {
        return orderRepository.findByOrderNo(orderNo)
                .map(o -> new Basis(o.getSellerId(), o.platformSubsidy(), o.getCouponSeq()));
    }

    /**
     * @param sellerId        정산을 받을 판매자
     * @param platformSubsidy 남은 줄의 플랫폼 부담분 합계
     * @param couponSeq       이 값을 계산한 시점의 쿠폰 몫 변경 순번
     */
    public record Basis(long sellerId, long platformSubsidy, int couponSeq) {
    }
}
