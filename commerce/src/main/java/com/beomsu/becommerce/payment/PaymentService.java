package com.beomsu.becommerce.payment;

import com.beomsu.becommerce.shared.AppClock;

import com.beomsu.becommerce.payment.recovery.PaymentRecoveryService;
import com.beomsu.becommerce.payment.internal.PaymentRepository;
import com.beomsu.becommerce.payment.internal.PaymentHistoryView;
import com.beomsu.becommerce.payment.internal.PaymentCancelView;
import com.beomsu.becommerce.payment.internal.PaymentCancelTx;
import com.beomsu.becommerce.payment.internal.Payment;
import java.time.Instant;
import com.beomsu.becommerce.payment.StuckPaymentInfo;
import com.beomsu.becommerce.payment.pg.PgApproveCommand;
import com.beomsu.becommerce.payment.pg.PgApproveResult;
import com.beomsu.becommerce.payment.pg.PgCancelCommand;
import com.beomsu.becommerce.payment.pg.PgCancelResult;
import com.beomsu.becommerce.payment.pg.PgCancelNotRetryableException;
import com.beomsu.becommerce.payment.pg.PgUnreachableException;
import com.beomsu.becommerce.payment.pg.PgClient;
import com.beomsu.becommerce.payment.pg.PgQueryResult;
import com.beomsu.becommerce.shared.Money;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * 결제 애플리케이션 서비스 — payment 모듈의 공개 진입점.
 *
 * <p>승인/취소를 오케스트레이션한다. 금액 위변조 검증은 주문 금액의 소유자인 order 모듈이
 * 담당하므로, 이 서비스는 이미 검증된 금액을 받는다고 가정한다.
 * PG 호출 결과는 3-상태(SUCCESS/FAILED/TIMEOUT)로 나뉘며, TIMEOUT은 UNKNOWN으로 보존한다.
 */
@Service
@RequiredArgsConstructor
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository paymentRepository;
    private final PgClient pgClient;
    private final PaymentCancelTx cancelTx;
    private final ApplicationEventPublisher events;
    private final MeterRegistry meterRegistry;

    /**
     * 데드라인 전파(#409, 27절⑦) 켬/끔. 필드에 기본값을 둔다 — {@code @Value}는 스프링이 빈을 만들 때만
     * 채워지고, {@code @RequiredArgsConstructor}는 final 필드만 생성자에 넣으므로 이 필드를 final로 두면
     * 기존 테스트의 생성자 호출이 모두 깨진다(OrderExpiryService와 같은 패턴).
     */
    @Value("${payment.deadline-check.enabled:true}")
    private boolean deadlineCheckEnabled = true;

    /**
     * 승인 1단계 — 결제를 IN_PROGRESS로 적재한다(예약). PG 콜 <b>전</b>에 짧은 트랜잭션으로 커밋된다.
     *
     * <p>ADR-007의 사가 이행: 체크아웃은 예약(tx)→PG(tx 밖)→확정(tx) 3단계로, PG 외부 콜 동안 DB
     * 커넥션을 붙잡지 않는다. 이 메서드가 그 1단계다. 레코드를 PG 콜 전에 커밋해 두므로, 크래시 후에도
     * 복구 배치가 이 IN_PROGRESS 레코드를 찾아 PG 조회로 확정할 수 있다(charge 크래시 안전성↑).
     *
     * @return 적재된 결제의 id
     */
    @Transactional
    public Long beginApproval(String orderNo, String paymentKey, Money amount) {
        return beginApproval(orderNo, paymentKey, amount, 0);
    }

    /** 할부 개월을 함께 받는 형태. 0이면 일시불이다. */
    @Transactional
    public Long beginApproval(String orderNo, String paymentKey, Money amount, int installmentMonths) {
        Payment payment = Payment.initiate(orderNo, amount, installmentMonths);
        payment.startApproval(paymentKey);
        paymentRepository.save(payment);
        return payment.getId();
    }

    /**
     * 승인 2단계 — PG 승인 API를 호출한다. <b>트랜잭션 밖</b>에서 실행되어 외부 응답 동안 DB 커넥션을
     * 점유하지 않는다(느린 PG가 커넥션 풀을 마르게 하지 않게 하는 핵심). 결과만 반환하고 DB는 건드리지 않는다.
     * 내부 PG 타입은 모듈 노출용 {@link ApprovalOutcome}로 매핑해 돌려준다(order가 불투명하게 전달).
     */
    public ApprovalOutcome pgApprove(String orderNo, String paymentKey, Money amount) {
        return pgApprove(orderNo, paymentKey, amount, 0, null);
    }

    /** 할부 개월을 함께 보내는 형태. 0이면 일시불이다. */
    public ApprovalOutcome pgApprove(String orderNo, String paymentKey, Money amount, int installmentMonths) {
        return pgApprove(orderNo, paymentKey, amount, installmentMonths, null);
    }

    /**
     * 결제 시도 id({@code paymentId})를 함께 받는 형태. PG {@code Idempotency-Key}를 시도마다 다르게
     * 만드는 데 쓴다(#402): {@link #beginApproval}이 시도마다 새 {@link Payment}를 만들고 id를 돌려주므로,
     * 그 id를 orderNo와 묶어 키로 쓴다. 토스 멱등키는 15일 유효하고 같은 키로 다시 요청하면 첫 응답을
     * 그대로 돌려주는데(토스 문서, using-api/idempotency-key), 주문번호만 키로 쓰면 거절 뒤 같은
     * 주문으로 재시도했을 때 이전 거절 응답이 그대로 돌아올 위험이 있다. {@code paymentId}가 없으면
     * (null) 주문번호만 키로 쓴다(옛 동작, 호출부가 시도 id를 아직 안 넘기는 경로용).
     */
    public ApprovalOutcome pgApprove(String orderNo, String paymentKey, Money amount, int installmentMonths,
                                      Long paymentId) {
        return pgApprove(orderNo, paymentKey, amount, installmentMonths, paymentId, null);
    }

    /**
     * 서버 시계 기준 마감 시각(밀리초 epoch)을 함께 받는 형태(#409 데드라인 전파, 27절⑦). {@code null}이면
     * 데드라인을 확인하지 않는다(옛 동작, 호출부가 아직 데드라인을 안 넘기는 경로용).
     *
     * <p>PG를 부르기 <b>직전</b>, 즉 {@link com.beomsu.becommerce.payment.pg.ResilientPgClient}가 상한
     * 세마포어를 잡기 전에 확인한다. 이미 지난 데드라인이면 PG 콜 자체를 생략하고 확정 실패로 돌린다 —
     * 상한 세마포어를 잡지 않으므로(닿지 않은 것이 보장되므로) FAILED가 맞다(ADR-020의 failover 판정과
     * 같은 규칙). 고객이 이미 화면을 떠났거나 재시도한 요청이 PG 슬롯을 붙잡고 있는 것을 막는다.
     *
     * <p>{@code payment.deadline-check.enabled}(기본 true)로 끌 수 있다 — 측정에서 "넣기 전" 대조군을
     * 같은 코드로 재현할 때 쓴다.
     */
    public ApprovalOutcome pgApprove(String orderNo, String paymentKey, Money amount, int installmentMonths,
                                      Long paymentId, Long clientDeadlineMs) {
        if (deadlineCheckEnabled && clientDeadlineMs != null && AppClock.clock().millis() > clientDeadlineMs) {
            meterRegistry.counter("payment.pg.approval.deadline_skipped").increment();
            meterRegistry.counter("payment.confirm", "outcome", "failed").increment();
            log.info("클라이언트 데드라인 경과 — PG 호출 생략, 확정 실패로 처리: {}", orderNo);
            return new ApprovalOutcome(ApprovalOutcome.Result.FAILED, null,
                    "고객이 이미 응답을 기다리지 않는 요청이라 PG를 호출하지 않았습니다");
        }
        String idempotencyKey = paymentId != null ? orderNo + ":" + paymentId : orderNo;
        PgApproveResult result = pgClient.approve(
                new PgApproveCommand(paymentKey, orderNo, amount.minorUnit(), installmentMonths, idempotencyKey));
        // 관측성: 승인 결과를 결과별로 계측한다. Grafana의 "결제 성공률" 패널의 소스.
        meterRegistry.counter("payment.confirm", "outcome", result.outcome().name().toLowerCase())
                .increment();
        return new ApprovalOutcome(
                ApprovalOutcome.Result.valueOf(result.outcome().name()), result.method(),
                result.failReason(), result.provider(), result.cardFingerprint());
    }

    /**
     * 승인 3단계 — PG 결과를 결제 레코드에 반영한다(확정). 짧은 트랜잭션. 호출자(체크아웃 확정 tx)에 합류한다.
     *
     * <p><b>멱등</b>: IN_PROGRESS일 때만 전이한다. 재배달·복구로 두 번 호출돼도 이미 확정된(DONE/ABORTED/
     * UNKNOWN) 결제는 현재 상태를 그대로 반영한 결과를 돌려준다 — 멈춘 사가 복구가 이 메서드를 재실행해도 안전.
     */
    @Transactional
    public ConfirmResult applyResult(Long paymentId, ApprovalOutcome outcome) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentException("PAYMENT_NOT_FOUND", "결제 없음: " + paymentId));

        if (payment.getStatus() != PaymentStatus.IN_PROGRESS) {
            // 이미 확정됨(재실행) — 현재 상태를 그대로 반영해 멱등 반환.
            return new ConfirmResult(payment.getId(), payment.getStatus(),
                    payment.getMethod(), "이미 처리됨");
        }

        ConfirmResult confirmResult = switch (outcome.result()) {
            case SUCCESS -> {
                // 어느 PG가 승인했는지 함께 적는다. 취소를 어디로 보낼지가 여기서 정해진다
                payment.approve(outcome.method(), outcome.provider(), outcome.cardFingerprint());
                events.publishEvent(new PaymentConfirmedEvent(
                        payment.getOrderNo(), payment.getId(), payment.getAmount(), payment.getApprovedAt()));
                yield new ConfirmResult(payment.getId(), payment.getStatus(), outcome.method(), "승인 완료");
            }
            case FAILED -> {
                payment.abort(outcome.failReason());
                yield new ConfirmResult(payment.getId(), payment.getStatus(), null, outcome.failReason());
            }
            case TIMEOUT -> {
                // 미확정: 실패로 단정하지 않는다. 복구 배치가 확정한다.
                payment.markUnknown(outcome.failReason());
                yield new ConfirmResult(payment.getId(), payment.getStatus(), null,
                        "결제 결과를 확인하고 있습니다. 잠시 후 다시 확인해 주세요.");
            }
        };
        // 이 트랜잭션 안 managed 엔티티라 커밋 시 flush되지만, 전이 확정을 명시하려 saveAndFlush(pay-26).
        paymentRepository.saveAndFlush(payment);
        return confirmResult;
    }

    /**
     * 멈춘 사가 복구용 — 주문의 카드 결제가 IN_PROGRESS로 멈춰 있으면 PG 조회로 확정(DONE/ABORTED)하고,
     * 확정 결과를 order 모듈에 노출한다. 카드 결제가 없으면(전액 포인트) empty를 돌려준다.
     *
     * <p>PG 조회→확정 로직은 {@link PaymentRecoveryService#resolveByPaymentKey}와 같은 계열이다.
     * 이미 확정된 결제는 재조회하지 않고 현재 상태를 매핑해 돌려준다(멱등).
     */
    @Transactional
    public Optional<StuckPaymentInfo> resolveStuckPayment(String orderNo) {
        Optional<Payment> found = paymentRepository.findFirstByOrderNoOrderByIdDesc(orderNo);
        if (found.isEmpty()) {
            return Optional.empty(); // 카드 결제 없음(전액 포인트)
        }
        Payment payment = found.get();
        // IN_PROGRESS(예약 후 크래시)뿐 아니라 UNKNOWN(타임아웃 미확정)도 PG 조회로 재확정한다 —
        // PaymentRecoveryService.resolveByPaymentKey와 같은 계열. UNKNOWN을 재조회하지 않으면 타임아웃
        // 체크아웃이 이 배치 단독으로 영구 미완결된다.
        if (payment.getStatus() == PaymentStatus.IN_PROGRESS
                || payment.getStatus() == PaymentStatus.UNKNOWN) {
            PgQueryResult pg = pgClient.query(payment.getPaymentKey(), payment.getPgProvider());
            switch (pg.status()) {
                case APPROVED -> {
                    payment.confirmByRecovery(pg.method());
                    paymentRepository.saveAndFlush(payment);
                    events.publishEvent(new PaymentConfirmedEvent(
                            payment.getOrderNo(), payment.getId(), payment.getAmount(), payment.getApprovedAt()));
                }
                // NOT_FOUND(승인 미완료)·CANCELED(PG에서 취소됨) 모두 "성공한 결제 아님" → ABORTED로 확정한다.
                // IN_PROGRESS→CANCELED는 전이표상 불법이므로 abortByRecovery로 통일한다(IN_PROGRESS·UNKNOWN 모두 합법).
                case NOT_FOUND -> {
                    payment.abortByRecovery("복구: PG에 결제 정보 없음(승인 미완료)");
                    paymentRepository.saveAndFlush(payment);
                }
                case CANCELED -> {
                    payment.abortByRecovery("복구: PG에서 취소됨(승인 미완료)");
                    paymentRepository.saveAndFlush(payment);
                }
                // PG 기록 없음(404 · 빈 응답)은 결제 유효 시간이 지난 뒤에만 실패로 닫는다.
                // 그 전에는 아래에서 결과 모름으로 돌려준다(PgPaymentStatus.MISSING).
                case MISSING -> {
                    if (payment.getRequestedAt() != null
                            && !AppClock.now().isBefore(payment.getRequestedAt().plus(stuckMissingGrace()))) {
                        payment.abortByRecovery("복구: PG 기록 없음이 유예 뒤에도 계속됨");
                        paymentRepository.saveAndFlush(payment);
                    }
                }
                // PG가 아직 진행 중이면 아무것도 확정하지 않는다. 아래에서 결과 모름으로 돌려준다.
                case IN_PROGRESS -> { }
            }
        }
        ApprovalOutcome outcome = outcomeOf(payment);
        return Optional.of(new StuckPaymentInfo(payment.getId(), payment.getAmount(), outcome));
    }

    /**
     * 복구 뒤 결제 상태를 주문 쪽에 넘길 결과로 옮긴다.
     *
     * <p><b>확정되지 않은 결제를 FAILED 로 넘기지 않는다.</b> FAILED 를 받은 {@code settle} 은 결제를
     * ABORTED 로 바꾸고 주문을 결제 대기로 되돌려 다른 수단의 재시도를 연다. PG 가 진행 중이라고 답한
     * 결제가 그 뒤에 승인되면 이중 결제가 된다. 그래서 IN_PROGRESS · UNKNOWN 은 TIMEOUT 으로 넘겨
     * 결제는 결과 모름으로, 주문은 결제 중으로 남기고 복구 배치가 PG 조회로 마저 확정하게 한다.
     */
    static ApprovalOutcome outcomeOf(Payment payment) {
        return switch (payment.getStatus()) {
            case DONE -> new ApprovalOutcome(ApprovalOutcome.Result.SUCCESS, payment.getMethod(), null);
            case IN_PROGRESS, UNKNOWN -> new ApprovalOutcome(ApprovalOutcome.Result.TIMEOUT, null,
                    "복구: PG 결과 확정 전");
            default -> new ApprovalOutcome(ApprovalOutcome.Result.FAILED, null, "복구: 승인 미완료");
        };
    }

    /** {@code PaymentRecoveryService} 와 같은 설정을 쓴다(app.recovery.missing-grace). */
    @org.springframework.beans.factory.annotation.Value("${app.recovery.missing-grace:30m}")
    private java.time.Duration missingGrace = java.time.Duration.ofMinutes(30);

    private java.time.Duration stuckMissingGrace() {
        return missingGrace != null && !missingGrace.isNegative() ? missingGrace : java.time.Duration.ofMinutes(30);
    }

    /**
     * 결제 취소(전액/부분) — 취소 사가의 오케스트레이터.
     *
     * <p>이 메서드에는 {@code @Transactional}이 없다. 대상 확정(tx) → <b>PG 취소(tx 밖)</b> →
     * 결과 반영(tx) 3단계로 나눠, 느린 PG가 DB 커넥션을 붙잡지 않게 한다({@link PaymentCancelTx}).
     */
    public void cancel(Long paymentId, Money cancelAmount, String reason) {
        PaymentCancelTx.CancelTarget target = cancelTx.resolveById(paymentId, cancelAmount);
        PgCancelResult result = pgClient.cancel(new PgCancelCommand(
                target.paymentKey(), cancelAmount.minorUnit(), reason, target.cancelSeq(),
                target.provider()));
        cancelTx.apply(target.paymentKey(), target.cancelSeq(), cancelAmount, reason,
                result.transactionKey());
    }

    /**
     * 주문번호로 성공한 결제를 찾아 취소한다. order 모듈의 취소 오케스트레이션이 호출한다.
     * 전액 포인트 결제(카드 결제 없음)면 취소할 결제가 없으므로 호출되지 않는다.
     */
    public void cancelByOrderNo(String orderNo, Money cancelAmount, String reason) {
        PaymentCancelTx.CancelTarget target = cancelTx.resolveByOrderNo(orderNo, cancelAmount);
        PgCancelResult result;
        try {
            result = pgClient.cancel(new PgCancelCommand(
                    target.paymentKey(), cancelAmount.minorUnit(), reason, target.cancelSeq(),
                    target.provider()));
        } catch (PgCancelNotRetryableException e) {
            // PG 내부 예외를 모듈 밖으로 새게 두지 않는다. 호출자(보상 실행기)는 "재시도해도 같다"는
            // 사실만 알면 되므로 payment 모듈의 코드로 번역해 넘긴다.
            throw new PaymentException("CANCEL_NOT_RETRYABLE", e.getMessage());
        } catch (org.springframework.web.client.ResourceAccessException e) {
            // 취소 결과가 미확정인 실패도 같은 이유로 payment 모듈의 코드로 번역한다. 보상 실행기가
            // "재시도하면 되나"뿐 아니라 "결과를 아나"까지 구분해 기록해야 하는데, 그 판별 기준
            // (connect 단계 실패 = 요청 바이트 미전송)은 PG 어댑터 계층에만 있다. order 모듈이
            // payment.pg 를 직접 참조할 수 없으므로(모듈 경계) 여기서 판별해 코드로 실어 보낸다.
            if (PgUnreachableException.isConnectFailure(e)) {
                throw new PaymentException("CANCEL_CONNECT_FAILED", e.getMessage());
            }
            throw new PaymentException("CANCEL_OUTCOME_UNKNOWN", e.getMessage());
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            // 5xx 는 코드와 무관하게 결과 미확정이다(승인 쪽 TossPgClient 와 같은 규칙) — PG 가 처리를
            // 마쳤을 수 있으므로 확정 실패로 적으면 안 된다. 4xx 는 어댑터가 확정 실패/재시도 무의미로
            // 이미 분류했거나 그대로 올라온 확정 실패라 기존 흐름을 유지한다.
            if (e.getStatusCode().is5xxServerError()) {
                throw new PaymentException("CANCEL_OUTCOME_UNKNOWN", e.getMessage());
            }
            throw e;
        }
        cancelTx.apply(target.paymentKey(), target.cancelSeq(), cancelAmount, reason,
                result.transactionKey());
    }

    /** 주문의 카드 취소 가능 잔액. 성공한 결제가 없으면(전액 포인트 등) 0. */
    @Transactional(readOnly = true)
    public long cardBalance(String orderNo) {
        return paymentRepository.findFirstByOrderNoAndStatusIn(orderNo, PaymentCancelTx.CANCELABLE)
                .map(Payment::getBalanceAmount)
                .orElse(0L);
    }

    /**
     * 주문의 <b>승인 완료(DONE)</b> 결제 금액 — 차지백 검증용. 승인된 카드 결제가 없으면 empty.
     * dispute가 차지백 금액이 원 결제 금액을 넘지 않는지, 실존 주문인지 대조할 때 쓴다(가짜/과다 차지백 차단).
     */
    @Transactional(readOnly = true)
    public Optional<Long> approvedAmountByOrderNo(String orderNo) {
        return paymentRepository.findFirstByOrderNoAndStatusIn(orderNo, List.of(PaymentStatus.DONE))
                .map(Payment::getAmount);
    }

    // --- 조회(read-only) 지원: order 모듈의 조회 오케스트레이션이 소유권 검증 후 호출한다 ---

    /**
     * 결제의 주문번호 — 소유권 검증용. 결제↔주문 매핑은 order가 소유하므로, order가 이 orderNo로
     * 주문을 로드해 {@code verifyOwner}로 IDOR을 막은 뒤에만 상세 조회로 넘어간다. 없으면 empty(404).
     */
    @Transactional(readOnly = true)
    public Optional<String> orderNoOf(long paymentId) {
        return paymentRepository.findById(paymentId).map(Payment::getOrderNo);
    }

    /**
     * 결제의 PG 결제 키 — fraud 모듈의 비동기 사후탐지가 결제 완료 이벤트를 받아 카드(=paymentKey)
     * 기준 룰을 재평가하기 위해 조회한다. 결제 이벤트는 Zero-Payload라 카드 키를 싣지 않으므로,
     * fraud가 paymentId로 여기서 키를 되읽는다. 없으면 empty(사후탐지는 조용히 skip).
     */
    @Transactional(readOnly = true)
    public Optional<String> paymentKeyOf(long paymentId) {
        return paymentRepository.findById(paymentId).map(Payment::getPaymentKey);
    }

    /**
     * 사후 탐지가 이력을 묶을 키 — 카드 지문이 있으면 그것, 없으면 결제 키.
     *
     * <p><b>폴백이 뜻하는 것을 알고 써야 한다.</b> 결제 키로 떨어지면 그 건은 <b>자기 자신하고만
     * 묶이므로</b> 창에 한 줄만 들어온다. 카드 결제가 아니거나 PG 가 카드 정보를 안 주는 경우이고,
     * 이미 쌓인 결제도 전부 여기에 해당한다. 그 상태에서 나온 점수는 <b>과거를 못 본 점수</b>다.
     */
    @Transactional(readOnly = true)
    public Optional<String> historyKeyOf(long paymentId) {
        return paymentRepository.findById(paymentId)
                .map(p -> p.getCardFingerprint() != null ? p.getCardFingerprint() : p.getPaymentKey());
    }

    /** 결제 상세(이력·취소 포함). 엔티티가 아닌 뷰 record로 반환해 모듈 경계를 지킨다. 없으면 empty. */
    @Transactional(readOnly = true)
    public Optional<PaymentDetailView> getDetail(long paymentId) {
        return paymentRepository.findById(paymentId).map(this::toDetailView);
    }

    private PaymentDetailView toDetailView(Payment payment) {
        List<PaymentHistoryView> history = payment.getHistories().stream()
                .map(h -> new PaymentHistoryView(h.getFromStatus().name(), h.getToStatus().name(),
                        h.getTriggeredBy().name(), h.getCreatedAt()))
                .toList();
        // 별도 취소 엔티티가 없으므로 취소를 상태 이력에서 투영한다: toStatus가 (부분)취소인 전이만 필터.
        List<PaymentCancelView> cancels = payment.getHistories().stream()
                .filter(h -> h.getToStatus() == PaymentStatus.CANCELED
                        || h.getToStatus() == PaymentStatus.PARTIAL_CANCELED)
                .map(h -> new PaymentCancelView(h.getToStatus().name(), h.getReason(), h.getCreatedAt()))
                .toList();
        return new PaymentDetailView(payment.getId(), payment.getOrderNo(),
                payment.getStatus().name(), payment.getAmount(), payment.getBalanceAmount(),
                history, cancels);
    }

    /**
     * 주문의 대표 결제 상태 — 주문 조회 뷰에 함께 싣는다. 재시도로 결제가 여러 건이면 <b>최신 시도</b>
     * (id 내림차순)의 상태를 대표로 삼는다. 이래야 UNKNOWN→DONE 확정 진행을 주문 폴링으로도
     * 관찰할 수 있다. 결제 시도가 아예 없으면 empty(주문 뷰에서 null/"NONE").
     */
    @Transactional(readOnly = true)
    public Optional<String> paymentStatusByOrderNo(String orderNo) {
        return paymentRepository.findFirstByOrderNoOrderByIdDesc(orderNo)
                .map(p -> p.getStatus().name());
    }


    /**
     * 이 결제가 주문의 <b>현재</b> 시도인지(#543). 재시도의 Phase 0 가 앞 시도를 PG 조회로 닫고 새 시도를 시작한 뒤에
     * 앞 시도의 승인 응답이 늦게 도착하면, 그 응답은 이미 지난 시도의 것이다. 그 결과로 주문 · 포인트 · 재고를
     * 건드리면 진행 중인 새 시도를 망친다(결정적 시뮬레이션 seed 199 에서 이중 결제로 이어짐).
     */
    @Transactional(readOnly = true)
    public boolean isCurrentAttempt(String orderNo, Long paymentId) {
        return paymentRepository.findFirstByOrderNoOrderByIdDesc(orderNo)
                .map(p -> p.getId().equals(paymentId))
                .orElse(false);
    }
}
