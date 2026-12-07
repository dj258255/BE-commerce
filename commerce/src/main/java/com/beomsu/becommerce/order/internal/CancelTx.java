package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.shared.AppClock;

import com.beomsu.becommerce.order.OrderCouponSubsidyChangedEvent;
import com.beomsu.becommerce.order.catalog.StockDeductionService;
import com.beomsu.becommerce.order.internal.RefundAllocator.RefundAllocation;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.point.PointService;
import com.beomsu.becommerce.wallet.WalletService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 취소 사가의 <b>트랜잭션 경계</b> — 계획(Phase 1)과 정산(Phase 3)을 각각 짧은 트랜잭션으로 담는다.
 * 그 사이의 카드 취소(Phase 2)는 {@link CancelService}가 트랜잭션 밖에서 payment 모듈에 위임한다.
 *
 * <p>승인 경로의 {@code CheckoutTx}와 같은 구조다. 외부 PG 호출이 트랜잭션 안에 있으면 느린 PG가
 * 주문·포인트·월렛·재고 행을 잠근 채 DB 커넥션을 붙잡아, 폭주 시 풀이 마른다.
 *
 * <p><b>환불을 Phase 3에 모은 이유</b> — 포인트·월렛 환불을 PG 호출 전에 하면, PG가 실패해 재시도할 때
 * 잔여 환불 가능액이 이미 줄어 있어 <b>배분이 달라진다</b>(포인트 몫이 카드 몫으로 밀린다). 계획 단계를
 * 읽기 전용으로 두면 몇 번을 재시도해도 같은 배분이 나오고, PG 멱등키가 같은 금액으로 유지된다.
 */
@Component
class CancelTx {

    private final OrderRepository orderRepository;
    private final PaymentService paymentService;
    private final PointService pointService;
    private final WalletService walletService;
    private final StockDeductionService stockDeductionService;
    private final ApplicationEventPublisher events;

    CancelTx(OrderRepository orderRepository, PaymentService paymentService, PointService pointService,
             WalletService walletService, StockDeductionService stockDeductionService,
             ApplicationEventPublisher events) {
        this.orderRepository = orderRepository;
        this.paymentService = paymentService;
        this.pointService = pointService;
        this.walletService = walletService;
        this.stockDeductionService = stockDeductionService;
        this.events = events;
    }

    /**
     * 취소 계획 — Phase 2·3이 쓸 확정 정보. 재시도해도 같은 값이 나오도록 상태를 바꾸지 않고 계산한다.
     *
     * @param orderItemId 줄 단위 취소면 그 줄, 금액 단위 취소면 null
     * @param line        줄 단위 취소의 계산 결과, 금액 단위 취소면 null
     */
    /** 줄 취소 진행 표식의 임대 시간. 카드 취소 응답을 기다리는 시간보다 넉넉하게 둔다. */
    static final java.time.Duration LINE_CANCEL_LEASE = java.time.Duration.ofMinutes(5);

    record Plan(long userId, RefundAllocation alloc, boolean fully, Long orderItemId,
                LineCancelCalculator.Outcome line, LineCancelCalculator.BelowMinimumPolicy policy) {
        Plan(long userId, RefundAllocation alloc, boolean fully) {
            this(userId, alloc, fully, null, null, null);
        }
    }

    /**
     * Phase 1 — 계획(짧은 tx, 읽기 전용). 소유권·상태·금액을 검증하고 환불 배분을 계산한다.
     * 상태를 바꾸지 않으므로 재시도에 안전하다.
     */
    @Transactional(readOnly = true)
    public Plan plan(String orderNo, long cancelAmount, long authenticatedUserId) {
        if (cancelAmount <= 0) {
            throw new OrderException("INVALID_REQUEST", "취소 금액은 0보다 커야 합니다: " + cancelAmount);
        }
        Order order = orderRepository.findByOrderNo(orderNo)
                .orElseThrow(() -> OrderException.orderNotFound(orderNo));

        // 소유권 검증 — 남의 주문을 취소·환불받는 것(IDOR)을 막는다. 그 무엇보다 먼저.
        order.verifyOwner(authenticatedUserId);

        if (order.getStatus() != OrderStatus.PAID) {
            throw new OrderException("INVALID_STATE_TRANSITION", "결제 완료 주문만 취소할 수 있습니다.");
        }

        // 잔여 결제분 — 이미 환불된 몫을 제외한 포인트·월렛·카드 잔액.
        long paidByPoint = pointService.refundableAmount(orderNo);
        long paidByWallet = walletService.refundableAmount(orderNo);
        long paidByCard = paymentService.cardBalance(orderNo);

        RefundAllocation alloc;
        try {
            alloc = RefundAllocator.allocate(cancelAmount, paidByPoint, paidByWallet, paidByCard);
        } catch (IllegalArgumentException e) {
            throw new OrderException("CANCEL_AMOUNT_EXCEEDED", e.getMessage());
        }
        boolean fully = (cancelAmount == paidByPoint + paidByWallet + paidByCard);
        if (!fully && (order.hasCoupon() || order.hasCanceledLine())) {
            // 금액 단위 부분 취소는 어느 줄을 돌려주는지 모른다. 쿠폰 주문에서는 줄마다 할인과 부담 주체가 달라
            // 금액만으로는 환불액도 정산에서 뺄 몫도 정할 수 없다. 줄 취소가 섞인 주문도 남은 줄과 잔액이 어긋난다.
            throw new OrderException("LINE_CANCEL_ONLY",
                    "쿠폰을 쓴 주문이나 일부 상품을 취소한 주문은 상품 단위로 취소해 주세요.");
        }
        return new Plan(order.getUserId(), alloc, fully);
    }

    /**
     * 줄 단위 취소의 계획(짧은 tx, 읽기 전용). 환불액은 그 줄에 주문 시점에 안분해 둔 할인을 뺀 금액이고,
     * 쿠폰 문턱이 깨질 때의 처리는 {@code policy} 를 따른다({@link LineCancelCalculator}).
     *
     * <p>남은 줄이 낸 금액의 합과 결제 수단별 잔액의 합이 다르면 거절한다. 같은 주문에 다른 취소가 끼어들었거나
     * 금액 단위 부분 취소가 섞여, 줄 기준 계산이 실제로 남은 돈과 맞지 않는다는 뜻이다.
     */
    @Transactional
    public Plan planLine(String orderNo, long orderItemId, long authenticatedUserId,
                         LineCancelCalculator.BelowMinimumPolicy policy) {
        Order order = orderRepository.findByOrderNo(orderNo)
                .orElseThrow(() -> OrderException.orderNotFound(orderNo));
        order.verifyOwner(authenticatedUserId);
        if (order.getStatus() != OrderStatus.PAID) {
            throw new OrderException("INVALID_STATE_TRANSITION", "결제 완료 주문만 취소할 수 있습니다.");
        }
        LineCancelCalculator.Outcome outcome = order.previewLineCancel(orderItemId, policy);

        long paidByPoint = pointService.refundableAmount(orderNo);
        long paidByWallet = walletService.refundableAmount(orderNo);
        long paidByCard = paymentService.cardBalance(orderNo);
        long refundable = paidByPoint + paidByWallet + paidByCard;
        if (refundable != order.remainingPaid()) {
            throw new OrderException("CANCEL_STATE_MISMATCH",
                    "남은 상품 금액(%d)과 환불 가능 잔액(%d)이 맞지 않습니다. 잠시 뒤 다시 시도해 주세요."
                            .formatted(order.remainingPaid(), refundable));
        }
        RefundAllocation alloc = RefundAllocator.allocate(outcome.refund(), paidByPoint, paidByWallet, paidByCard);
        // 카드 취소(Phase 2) 전에 주문 단위로 줄 취소를 하나로 줄 세운다. 표식을 세운 쪽만 카드 취소로 간다.
        // 임대가 지나 넘겨받은 경우 앞 요청의 카드 취소가 이미 나갔다면 위 잔액 대조가 먼저 멈춘다.
        order.claimLineCancel(AppClock.now(), LINE_CANCEL_LEASE);
        orderRepository.saveAndFlush(order);
        return new Plan(order.getUserId(), alloc, outcome.lastLine(), orderItemId, outcome, policy);
    }

    /**
     * Phase 3 — 정산(짧은 tx). 카드 취소가 끝난 뒤 내부 자원을 되돌린다. 포인트·월렛 환불과 적립 회수는
     * orderNo 멱등이라, Phase 2와 3 사이에서 앱이 죽어 재시도로 다시 들어와도 이중 환불되지 않는다.
     */
    @Transactional
    public CancelResult settle(String orderNo, Plan plan) {
        Order order = orderRepository.findByOrderNo(orderNo)
                .orElseThrow(() -> OrderException.orderNotFound(orderNo));
        RefundAllocation alloc = plan.alloc();

        // 환불·상태 변경보다 <b>먼저</b> Order 버전을 올려 직렬화한다 — 모든 취소 유형에 건다. 부분취소는
        // 상태를 바꾸지 않아 저장이 없고, 전액취소도 지금까지는 상태 전이 저장이 환불 <b>뒤</b>여서, 같은
        // 주문의 동시 취소가 겹치면 환불(비멱등)이 먼저 나간 뒤에야 충돌이 드러났다. 앞에서 flush 하면
        // 낙관 충돌이 환불 실행 전에 서고, 늦게 커밋하는 쪽은 환불째 롤백된다. 전액취소의 아래 상태 전이
        // 저장은 그대로 두어 flush 가 두 번이어도 무방하다.
        order.markCancelAttempted();
        orderRepository.saveAndFlush(order);

        // 줄 취소를 환불보다 먼저 반영한다. 이미 취소된 줄이면 여기서 멈춰 환불(비멱등)이 두 번 나가지 않는다.
        OrderItem canceledLine = null;
        boolean fully = plan.fully();
        if (plan.orderItemId() != null) {
            // 계획(Phase 1)과 지금 사이에 같은 주문의 다른 줄 취소가 끝났을 수 있다. 계획 때의 결과를 그대로 쓰면
            // 마지막 줄 판정과 할인 회수가 옛 상태 기준이 된다. 지금 상태로 다시 계산해 그 결과를 반영한다.
            LineCancelCalculator.Outcome fresh = order.previewLineCancel(plan.orderItemId(), plan.policy());
            if (fresh.refund() != plan.line().refund()) {
                // 카드 취소는 계획 금액으로 이미 나갔다. 다른 금액으로 내부 상태를 확정하지 않고 멈춘다(ADR-089 남은 위험).
                throw new OrderException("CANCEL_STATE_MISMATCH",
                        "같은 주문의 다른 취소와 겹쳐 환불액이 바뀌었습니다(계획 %d, 지금 %d)."
                                .formatted(plan.line().refund(), fresh.refund()));
            }
            canceledLine = order.applyLineCancel(plan.orderItemId(), fresh);
            fully = fresh.lastLine();
            order.releaseLineCancel();
        }

        if (alloc.fromPoint() > 0) {
            pointService.refund(plan.userId(), alloc.fromPoint(), orderNo);
        }
        if (alloc.fromWallet() > 0) {
            walletService.refund(plan.userId(), alloc.fromWallet(), orderNo);
        }

        // 적립 회수 — 실결제액(카드+월렛)으로 낸 몫을 되돌렸으니 그 몫의 적립도 회수한다(포인트 파밍 방지).
        // 포인트로 낸 몫은 적립 대상이 아니었으니 회수 대상도 아니다.
        long refundedMoney = alloc.fromWallet() + alloc.fromCard();
        pointService.reverseEarn(plan.userId(), refundedMoney * CheckoutTx.EARN_RATE_PERCENT / 100, orderNo);

        if (canceledLine != null) {
            // 줄 단위라 그 줄의 수량만큼 재고를 되돌릴 수 있다(금액 단위 부분취소는 못 하던 일).
            stockDeductionService.restore(canceledLine.getProductId(), canceledLine.getQuantity());
        }

        boolean closes = fully && order.getStatus() == OrderStatus.PAID;
        if (closes) {
            // 전액 취소: 차감했던 재고를 복원하고 주문을 CANCELED로 전이한다. 앞서 줄 단위로 취소해 이미
            // 되돌린 줄은 건너뛴다.
            for (OrderItem item : order.getItems()) {
                if (!item.isCanceled()) {
                    stockDeductionService.restore(item.getProductId(), item.getQuantity());
                }
            }
            order.cancel();
        }
        // 금액 단위 부분취소는 수량 단위 재고에 매핑되지 않아 복원하지 않는다. 주문은 PAID 유지.

        if (closes || canceledLine != null) {
            // 상태 전이와 줄 취소를 saveAndFlush 한 번으로 명시 영속한다. 이 경로는 조회와 변경 사이에 트랜잭션
            // 경계가 있어 엔티티가 detached일 수 있고, 그러면 dirty check가 아예 동작하지 않는다
            // (ReadOnlyFlushSemanticsTest ④). 같은 엔티티를 두 번 저장하면 마지막 줄 취소에서 낙관 충돌이 났다(#509).
            orderRepository.saveAndFlush(order);
        }

        if (canceledLine != null && order.hasCoupon()) {
            // 플랫폼 부담분은 결제 쪽에 흔적이 없어 주문이 직접 알린다. 줄 상태와 같은 트랜잭션에서 발행해
            // 이벤트 레지스트리(Outbox)가 함께 커밋한다.
            events.publishEvent(new OrderCouponSubsidyChangedEvent(
                    orderNo, order.getSellerId(), order.getCouponSeq(), order.platformSubsidy()));
        }

        return new CancelResult(orderNo, order.getStatus(),
                alloc.fromPoint(), alloc.fromWallet(), alloc.fromCard(), fully);
    }
}
