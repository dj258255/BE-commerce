package com.beomsu.becommerce.settlement.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 지급일이 된 정산을 지급 지시 표에 올리고 이벤트를 낸다(#559).
 *
 * <p>행 삽입과 이벤트 발행이 한 트랜잭션이라 Outbox 가 둘을 함께 커밋하거나 함께 버린다.
 * 인스턴스 둘이 같은 정산을 고르면 {@code INSERT IGNORE} 가 한쪽만 넣고, 넣은 쪽만 이벤트를 낸다.
 * 보류(PAYOUT_HELD)와 지급 확정(PAID_OUT)은 고르지 않는다. 보류가 풀려 CREATED 로 돌아오면 다음 주기가 고른다.
 */
class PayoutDispatchService {

    private static final Logger log = LoggerFactory.getLogger(PayoutDispatchService.class);

    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;
    private final int chunk;

    PayoutDispatchService(JdbcTemplate jdbc, ApplicationEventPublisher events, int chunk) {
        this.jdbc = jdbc;
        this.events = events;
        this.chunk = chunk;
    }

    /** @return 이번에 새로 올린 건수 */
    @Transactional
    public int enqueueDue(LocalDate today) {
        List<Object[]> due = jdbc.query("""
                SELECT s.id, s.payout_instruction_reference FROM settlements s
                WHERE s.status = 'CREATED' AND s.payout_date <= ?
                  AND NOT EXISTS (SELECT 1 FROM settlement_payout_dispatch d WHERE d.settlement_id = s.id)
                ORDER BY s.id LIMIT ?
                """, (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2)}, today, chunk);
        Timestamp now = Timestamp.from(Instant.now());
        int added = 0;
        for (Object[] row : due) {
            long id = (Long) row[0];
            String ref = (String) row[1];
            int n = jdbc.update("""
                    INSERT IGNORE INTO settlement_payout_dispatch
                      (settlement_id, instruction_reference, status, requested_at) VALUES (?, ?, 'REQUESTED', ?)
                    """, id, ref, now);
            if (n == 1) {
                events.publishEvent(new PayoutDispatchRequested(id, ref));
                added++;
            }
        }
        if (added > 0) {
            log.info("[payout-dispatch] 지급 지시 요청 {}건 (지급일 기준 {})", added, today);
        }
        return added;
    }
}
