package com.beomsu.becommerce.settlement.internal;

import java.time.LocalDate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 지급일이 된 정산을 주기마다 지급 지시 표에 올린다(#559). 게이트와 {@code @EnableScheduling} 짝은
 * {@link PayoutDispatchConfig} 가 같은 프로퍼티로 건다.
 */
@Component
@ConditionalOnProperty(name = "app.settlement.payout.dispatch.mode", havingValue = "share-group")
class PayoutDispatchScheduler {

    private static final Logger log = LoggerFactory.getLogger(PayoutDispatchScheduler.class);

    private final PayoutDispatchService service;

    PayoutDispatchScheduler(PayoutDispatchService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.settlement.payout.dispatch.interval-ms:60000}",
            initialDelayString = "${app.settlement.payout.dispatch.interval-ms:60000}")
    void run() {
        try {
            service.enqueueDue(LocalDate.now(SettlementService.SETTLEMENT_ZONE));
        } catch (Exception e) {
            log.error("[payout-dispatch] 지급 지시 요청 실패, 다음 주기에 다시", e);
        }
    }
}
