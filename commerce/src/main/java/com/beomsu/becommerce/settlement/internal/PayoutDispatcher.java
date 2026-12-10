package com.beomsu.becommerce.settlement.internal;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.beomsu.becommerce.settlement.internal.PayoutBank.BankPayout;
import com.beomsu.becommerce.settlement.internal.PayoutBank.PayoutInstruction;
import com.beomsu.becommerce.settlement.internal.PayoutBank.StaleFencingTokenException;

/**
 * 지급 지시 한 건을 처리한다(#559, ADR-094 · ADR-092 L7).
 *
 * <ol>
 *   <li>선점: 행을 잠그고 token 을 1 올린다. 남이 lease 를 쥐고 있으면 손대지 않는다</li>
 *   <li>CLAIMED 로 남은 행을 넘겨받았으면 앞 시도의 결과를 모른다. 은행에 reference 로 먼저 조회한다</li>
 *   <li>호출 직전에 내 token 이 아직 행의 token 인지 다시 본다(ADR-092 L2)</li>
 *   <li>은행이 작은 token 을 거절하면 늦게 깨어난 앞 주인이다. 손을 뗀다</li>
 *   <li>결과를 모르면 lease 를 풀고 다시 배달을 기다린다. 다음 시도는 넘겨받기라 조회부터 한다</li>
 * </ol>
 *
 * <p>은행 호출은 트랜잭션 밖에서 한다. 호출 동안 DB 커넥션과 행 잠금을 쥐지 않는다.
 */
class PayoutDispatcher {

    private static final Logger log = LoggerFactory.getLogger(PayoutDispatcher.class);

    enum Outcome {
        /** 이번 시도가 지시를 보냈다 */
        SENT(true),
        /** 넘겨받아 조회해 보니 앞 시도가 이미 보냈다 */
        LOOKUP_FOUND(true),
        /** 이미 SENT */
        ALREADY_SENT(true),
        /** 내 token 이 낡았다(넘겨받힘). 은행이나 우리 검사가 막았다 */
        STALE(true),
        /** 보류 · 지급 확정 등으로 지시할 수 없는 정산. 행을 지워 다시 CREATED 가 되면 다시 고르게 한다 */
        NOT_PAYABLE(true),
        /** 지시 표에 행이 없다 */
        NOT_FOUND(true),
        /** 다른 consumer 가 lease 를 쥐고 있다. 다시 배달을 기다린다 */
        BUSY(false),
        /** 은행이 받았는지 모른다. 다시 배달을 기다린다 */
        UNKNOWN(false);

        /** true 면 레코드를 처리 끝(ACCEPT)으로, false 면 다시 배달(RELEASE)로 돌려준다 */
        final boolean done;

        Outcome(boolean done) {
            this.done = done;
        }
    }

    private record Claim(long token, boolean takeover, String reference, long sellerId, String currency,
                         long amount) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final PayoutBank bank;
    private final long leaseMs;
    private final Clock clock;

    PayoutDispatcher(JdbcTemplate jdbc, TransactionTemplate tx, PayoutBank bank, long leaseMs, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.bank = bank;
        this.leaseMs = leaseMs;
        this.clock = clock;
    }

    Outcome dispatch(long settlementId, String consumerId) {
        Object claimed = tx.execute(s -> claim(settlementId, consumerId));
        if (claimed instanceof Outcome early) {
            return early;
        }
        Claim c = (Claim) claimed;

        if (c.takeover()) {
            Optional<BankPayout> found = bank.lookup(c.reference());
            if (found.isPresent()) {
                markSent(settlementId, c.token(), found.get());
                log.info("[payout-dispatch] 넘겨받아 조회로 막음 settlement={} token={}", settlementId, c.token());
                return Outcome.LOOKUP_FOUND;
            }
        }

        if (!stillMine(settlementId, c.token(), consumerId)) {
            return Outcome.STALE;
        }
        BankPayout payout;
        try {
            payout = bank.send(new PayoutInstruction(c.reference(), c.sellerId(), c.currency(), c.amount(), c.token()));
        } catch (StaleFencingTokenException e) {
            log.warn("[payout-dispatch] 은행이 작은 token 을 거절 settlement={} token={}", settlementId, c.token());
            return Outcome.STALE;
        } catch (RuntimeException e) {   // PayoutResultUnknownException 과 그 밖의 호출 실패
            // 받았는지 모른다. lease 를 풀어 다음 배달이 바로 넘겨받게 한다. 넘겨받는 쪽은 조회부터 한다
            jdbc.update("UPDATE settlement_payout_dispatch SET lease_until = ? WHERE settlement_id = ? AND fencing_token = ?",
                    Timestamp.from(clock.instant()), settlementId, c.token());
            log.warn("[payout-dispatch] 결과 모름 settlement={} token={} 이유={}", settlementId, c.token(), e.toString());
            return Outcome.UNKNOWN;
        }
        if (!markSent(settlementId, c.token(), payout)) {
            // 은행은 받았지만 그사이 누가 넘겨받았다. 넘겨받은 쪽은 조회로 이 지시를 본다
            log.warn("[payout-dispatch] 보낸 뒤 넘겨받힘 settlement={} token={}", settlementId, c.token());
        }
        return Outcome.SENT;
    }

    private Object claim(long settlementId, String consumerId) {
        List<Object[]> rows = jdbc.query("""
                SELECT d.status, d.fencing_token, d.owner, d.lease_until, d.instruction_reference,
                       s.status, s.seller_id, s.currency, s.net_amount
                FROM settlement_payout_dispatch d JOIN settlements s ON s.id = d.settlement_id
                WHERE d.settlement_id = ? FOR UPDATE
                """, (rs, i) -> new Object[]{rs.getString(1), rs.getLong(2), rs.getString(3), rs.getTimestamp(4),
                rs.getString(5), rs.getString(6), rs.getLong(7), rs.getString(8), rs.getLong(9)}, settlementId);
        if (rows.isEmpty()) {
            return Outcome.NOT_FOUND;
        }
        Object[] r = rows.get(0);
        String status = (String) r[0];
        long token = (Long) r[1];
        String owner = (String) r[2];
        Timestamp leaseUntil = (Timestamp) r[3];
        Instant now = clock.instant();

        if ("SENT".equals(status)) {
            return Outcome.ALREADY_SENT;
        }
        if (!SettlementStatus.valueOf((String) r[5]).payable()) {
            // CLAIMED 인 채 보류됐다면 앞 시도가 은행에 보냈을 수 있다. 그때는 지우지 않고 사람에게 남긴다
            if ("REQUESTED".equals(status)) {
                jdbc.update("DELETE FROM settlement_payout_dispatch WHERE settlement_id = ?", settlementId);
            } else {
                log.error("[payout-dispatch] 지시 진행 중에 지급 불가 상태가 됨 settlement={} 정산상태={}", settlementId, r[5]);
            }
            return Outcome.NOT_PAYABLE;
        }
        if ("CLAIMED".equals(status) && leaseUntil != null && leaseUntil.toInstant().isAfter(now)
                && !consumerId.equals(owner)) {
            return Outcome.BUSY;
        }
        boolean takeover = "CLAIMED".equals(status);
        long next = token + 1;
        jdbc.update("""
                UPDATE settlement_payout_dispatch
                SET status = 'CLAIMED', fencing_token = ?, owner = ?, lease_until = ?, attempts = attempts + 1
                WHERE settlement_id = ?
                """, next, consumerId, Timestamp.from(now.plusMillis(leaseMs)), settlementId);
        return new Claim(next, takeover, (String) r[4], (Long) r[6], (String) r[7], (Long) r[8]);
    }

    private boolean stillMine(long settlementId, long token, String consumerId) {
        Integer n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM settlement_payout_dispatch
                WHERE settlement_id = ? AND status = 'CLAIMED' AND fencing_token = ? AND owner = ?
                """, Integer.class, settlementId, token, consumerId);
        return n != null && n == 1;
    }

    private boolean markSent(long settlementId, long token, BankPayout payout) {
        return jdbc.update("""
                UPDATE settlement_payout_dispatch SET status = 'SENT', bank_reference = ?, sent_at = ?
                WHERE settlement_id = ? AND fencing_token = ?
                """, payout.bankReference(), Timestamp.from(clock.instant()), settlementId, token) == 1;
    }
}
