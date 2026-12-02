-- 플랫폼 부담 쿠폰분을 판매자 정산에 반영한다(#510, ADR-089).
--
-- 정산 항목 금액(amount)은 고객이 낸 결제액이다. 플랫폼이 부담한 할인은 고객이 내지 않았지만 판매자가
-- 받아야 할 돈이라 따로 적고, 지급 기준액 = amount + platform_subsidy 로 집계한다. 값은 주문이 알린
-- 절대값이고 last_coupon_seq 로 재배달 · 역순 도착을 가린다.

ALTER TABLE settlement_items
    ADD COLUMN platform_subsidy          BIGINT NOT NULL DEFAULT 0 COMMENT '플랫폼 부담 쿠폰분(원). 지급 기준액에 더한다',
    ADD COLUMN last_coupon_seq           INT    NOT NULL DEFAULT 0 COMMENT '마지막으로 반영한 주문의 쿠폰 몫 변경 순번',
    ADD COLUMN subsidy_clawback_baseline BIGINT NULL COMMENT '정산 뒤 마지막으로 회수를 반영한 부담분';

-- 정산 뒤 부담분이 줄면 결제 취소처럼 다음 정산에서 회수한다. 결제 취소 순번과 쿠폰 몫 순번은 서로 다른
-- 줄이라 종류를 유니크 키에 넣는다. 기존 행은 전부 결제 취소 회수다.
ALTER TABLE settlement_adjustments
    ADD COLUMN kind VARCHAR(20) NOT NULL DEFAULT 'CANCEL' COMMENT 'CANCEL = 결제 취소, COUPON_SUBSIDY = 플랫폼 부담분 감소',
    DROP INDEX uk_settlement_adjustment_order_seq,
    ADD CONSTRAINT uk_settlement_adjustment_order_kind_seq UNIQUE (order_no, kind, cancel_seq);
