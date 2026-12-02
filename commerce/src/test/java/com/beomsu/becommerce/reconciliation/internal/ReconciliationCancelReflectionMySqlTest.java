package com.beomsu.becommerce.reconciliation.internal;

import com.beomsu.becommerce.payment.PaymentCanceledEvent;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 한 주문의 부분 취소가 두 번 이상이면 내부 기록이 모두 쌓이는지 실 MySQL 로 본다(#525).
 *
 * <p>첫 취소 뒤에는 같은 주문에 승인(seq 0)과 취소(seq 1) 두 행이 있다. 승인 스냅샷 확인을 주문번호 단건
 * 조회로 하면 두 번째 취소에서 결과가 둘이라 예외가 나고 그 취소가 영영 쌓이지 않는다. 단위 테스트는 저장소를
 * 목으로 바꿔 단건을 돌려줬기 때문에 이 경로를 보지 못했다.
 */
@Tag("integration")
@SpringBootTest
class ReconciliationCancelReflectionMySqlTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "ReconCancelReflection");
    }

    @Autowired ReconciliationService reconciliationService;
    @Autowired InternalRecordRepository internalRecords;
    @Autowired JdbcTemplate jdbc;

    @Test
    @DisplayName("부분 취소 두 번과 같은 취소의 재배달 뒤에 내부 기록은 승인 1행 + 취소 2행이다")
    void secondPartialCancelIsRecorded() {
        String orderNo = "recon-525-" + UUID.randomUUID();
        Instant approvedAt = Instant.parse("2026-12-01T03:00:00Z");
        internalRecords.save(InternalRecord.of(orderNo, 10_000, approvedAt));

        PaymentCanceledEvent first = new PaymentCanceledEvent(orderNo, 1L, 1, 3_000, 7_000, false,
                Instant.parse("2026-12-02T03:00:00Z"));
        PaymentCanceledEvent second = new PaymentCanceledEvent(orderNo, 1L, 2, 2_000, 5_000, false,
                Instant.parse("2026-12-02T04:00:00Z"));
        reconciliationService.reflectCancellation(first);
        reconciliationService.reflectCancellation(second);
        reconciliationService.reflectCancellation(second);   // 재배달

        assertThat(jdbc.queryForList("SELECT seq FROM internal_records WHERE order_no = ? ORDER BY seq",
                Integer.class, orderNo)).containsExactly(0, 1, 2);
        assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM internal_records WHERE order_no = ?",
                Long.class, orderNo)).isEqualTo(5_000L);
    }
}
