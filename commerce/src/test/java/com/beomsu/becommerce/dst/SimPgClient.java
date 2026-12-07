package com.beomsu.becommerce.dst;

import com.beomsu.becommerce.payment.pg.PgApproveCommand;
import com.beomsu.becommerce.payment.pg.PgApproveResult;
import com.beomsu.becommerce.payment.pg.PgCancelCommand;
import com.beomsu.becommerce.payment.pg.PgCancelNotRetryableException;
import com.beomsu.becommerce.payment.pg.PgCancelResult;
import com.beomsu.becommerce.payment.pg.PgClient;
import com.beomsu.becommerce.payment.pg.PgPaymentStatus;
import com.beomsu.becommerce.payment.pg.PgQueryResult;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;

/**
 * 시드로 구동되는 가짜 PG(#543). PG 쪽 진실, 곧 이 결제키가 실제로 승인됐는지를 쥔다.
 *
 * <p>정지 상태 불변식은 이 진실과 우리 DB를 맞춰 본다. 운영에서는 정산 파일 대사가 맡는 비교다.
 *
 * <p>실 PG(토스)와 맞춘 것: 모르는 키 조회는 {@code MISSING}(404), 처리 중은 {@code IN_PROGRESS}, 거절 ·
 * 중단은 {@code NOT_FOUND}. 기존 {@code FakePgClient}는 모르는 키에 NOT_FOUND를 줘서 "요청이 아직 PG에
 * 닿지 않은" 조회를 실 PG보다 빨리 실패로 확정한다.
 */
final class SimPgClient implements PgClient {

    enum Fate { OK, DECLINE, TIMEOUT_APPROVED, TIMEOUT_LOST, TIMEOUT_LATE }

    enum State { IN_PROGRESS, APPROVED, DECLINED, CANCELED }

    static final class Txn {
        final String paymentKey;
        final String orderNo;
        final long amount;
        State state;

        Txn(String paymentKey, String orderNo, long amount, State state) {
            this.paymentKey = paymentKey;
            this.orderNo = orderNo;
            this.amount = amount;
            this.state = state;
        }
    }

    private volatile SimScheduler sim;
    private final Map<String, Txn> truth = new LinkedHashMap<>();
    private Consumer<String> webhookSender = key -> { };
    private int webhookSeq;

    void attach(SimScheduler sim, Consumer<String> webhookSender) {
        this.sim = sim;
        this.webhookSender = webhookSender;
        this.truth.clear();
    }

    Map<String, Txn> truth() {
        return truth;
    }

    @Override
    public PgApproveResult approve(PgApproveCommand command) {
        SimScheduler s = sim;
        if (s == null || !s.onSimThread()) {
            return PgApproveResult.success("CARD");
        }
        Txn existing = truth.get(command.paymentKey());
        PgApproveResult response;
        if (existing != null) {
            // 같은 결제키 재전송(ResilientPgClient의 #395). PG는 멱등키로 같은 거래를 돌려준다
            response = switch (existing.state) {
                case APPROVED -> PgApproveResult.success("CARD");
                case DECLINED -> PgApproveResult.failed("거절(재전송)");
                case IN_PROGRESS -> PgApproveResult.timeout("처리 중(재전송)");
                case CANCELED -> PgApproveResult.failed("취소된 거래(재전송)");
            };
            s.log("pg.approve(resend) " + command.paymentKey() + " -> " + response.outcome());
        } else {
            Fate fate = pick(s.random());
            response = switch (fate) {
                case OK -> {
                    approveNow(s, command);
                    yield PgApproveResult.success("CARD");
                }
                case DECLINE -> {
                    truth.put(command.paymentKey(), new Txn(command.paymentKey(), command.orderNo(),
                            command.amount(), State.DECLINED));
                    yield PgApproveResult.failed("카드 거절");
                }
                case TIMEOUT_APPROVED -> {
                    approveNow(s, command);
                    yield PgApproveResult.timeout("응답 유실(승인됨)");
                }
                case TIMEOUT_LOST -> PgApproveResult.timeout("요청 유실(PG 기록 없음)");
                case TIMEOUT_LATE -> {
                    Txn txn = new Txn(command.paymentKey(), command.orderNo(), command.amount(), State.IN_PROGRESS);
                    truth.put(command.paymentKey(), txn);
                    Duration later = Duration.ofSeconds(20 + s.random().nextInt(600));
                    s.schedule(later, "pg-late-" + command.paymentKey(), () -> {
                        if (txn.state == State.IN_PROGRESS) {
                            txn.state = State.APPROVED;
                            s.log("pg late-approved " + txn.paymentKey);
                            maybeWebhook(s, txn.paymentKey);
                        }
                    });
                    yield PgApproveResult.timeout("응답 없음(PG 처리 중)");
                }
            };
            s.log("pg.approve " + command.paymentKey() + " fate=" + fate + " -> " + response.outcome());
        }
        // 응답이 돌아오는 동안 다른 행위자가 끼어들 수 있다. 여기서 프로세스가 죽을 수도 있다
        s.yieldPoint("pg.approve " + command.paymentKey());
        return response;
    }

    @Override
    public PgCancelResult cancel(PgCancelCommand command) {
        Txn txn = truth.get(command.paymentKey());
        SimScheduler s = sim;
        if (txn == null || txn.state == State.DECLINED || txn.state == State.IN_PROGRESS) {
            if (s != null) {
                s.log("pg.cancel " + command.paymentKey() + " -> 취소할 승인 없음");
            }
            throw new PgCancelNotRetryableException("NOT_CANCELABLE", "취소할 승인 없음: " + command.paymentKey());
        }
        if (txn.state == State.APPROVED) {
            txn.state = State.CANCELED;
        }
        if (s != null) {
            s.log("pg.cancel " + command.paymentKey() + " -> CANCELED");
        }
        return new PgCancelResult("tx-" + command.idempotencyKey());
    }

    @Override
    public PgQueryResult query(String paymentKey) {
        Txn txn = truth.get(paymentKey);
        PgQueryResult result;
        if (txn == null) {
            result = new PgQueryResult(PgPaymentStatus.MISSING, null);
        } else {
            result = switch (txn.state) {
                case IN_PROGRESS -> new PgQueryResult(PgPaymentStatus.IN_PROGRESS, null);
                case APPROVED -> new PgQueryResult(PgPaymentStatus.APPROVED, "CARD");
                case DECLINED -> new PgQueryResult(PgPaymentStatus.NOT_FOUND, null);
                case CANCELED -> new PgQueryResult(PgPaymentStatus.CANCELED, "CARD");
            };
        }
        SimScheduler s = sim;
        if (s != null && s.onSimThread()) {
            s.log("pg.query " + paymentKey + " -> " + result.status());
        }
        return result;
    }

    private void approveNow(SimScheduler s, PgApproveCommand command) {
        truth.put(command.paymentKey(), new Txn(command.paymentKey(), command.orderNo(), command.amount(),
                State.APPROVED));
        maybeWebhook(s, command.paymentKey());
    }

    /** 승인되면 웹훅을 0~2번 보낸다. 두 번째는 같은 이벤트의 재전송이거나 다른 이벤트다. */
    private void maybeWebhook(SimScheduler s, String paymentKey) {
        int n = s.random().nextInt(3);
        String eventId = "wh-" + (++webhookSeq);
        for (int i = 0; i < n; i++) {
            String id = (i == 1 && s.random().nextBoolean()) ? "wh-" + (++webhookSeq) : eventId;
            String body = "{\"eventId\":\"" + id + "\",\"eventType\":\"PAYMENT_STATUS_CHANGED\","
                    + "\"data\":{\"paymentKey\":\"" + paymentKey + "\",\"status\":\"DONE\"}}";
            s.schedule(Duration.ofSeconds(s.random().nextInt(120)), "webhook-" + id, () -> webhookSender.accept(body));
        }
    }

    private static Fate pick(Random rnd) {
        int r = rnd.nextInt(100);
        if (r < 40) {
            return Fate.OK;
        }
        if (r < 60) {
            return Fate.DECLINE;
        }
        if (r < 75) {
            return Fate.TIMEOUT_APPROVED;
        }
        if (r < 88) {
            return Fate.TIMEOUT_LOST;
        }
        return Fate.TIMEOUT_LATE;
    }
}
