package com.beomsu.becommerce.settlement.internal;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

interface SettlementAdjustmentRepository extends JpaRepository<SettlementAdjustment, Long> {

    /** 차기 정산이 집어갈 회수 대기분. */
    List<SettlementAdjustment> findByStatus(SettlementAdjustmentStatus status);

    boolean existsByOrderNoAndKindAndCancelSeq(String orderNo, SettlementAdjustment.Kind kind, int cancelSeq);

    /** 판매자 하나의 회수 대기분. 원래 정산의 판매자로 가린다(#510 전에는 판매자가 플랫폼 하나뿐이었다). */
    @org.springframework.data.jpa.repository.Query("""
            SELECT a FROM SettlementAdjustment a, Settlement s
            WHERE a.originalSettlementId = s.id AND a.status = :status AND s.sellerId = :sellerId
            ORDER BY a.id""")
    List<SettlementAdjustment> findPendingForSeller(
            @org.springframework.data.repository.query.Param("status") SettlementAdjustmentStatus status,
            @org.springframework.data.repository.query.Param("sellerId") long sellerId);
}
