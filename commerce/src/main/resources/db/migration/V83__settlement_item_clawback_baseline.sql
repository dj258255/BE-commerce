-- 정산된 뒤 마지막으로 회수를 반영한 잔액(#507).
--
-- SETTLED 항목의 amount 는 지급 대상이 된 금액이라 고치지 않는다. 회수액을
-- amount - 취소 후 잔액 으로 매번 구하면 두 번째 취소가 첫 회수분을 다시 회수한다.
-- 이 값을 기준으로 그 뒤로 줄어든 만큼만 회수한다. 정산 뒤 취소가 없으면 NULL.
ALTER TABLE settlement_items
    ADD COLUMN clawback_baseline BIGINT NULL COMMENT '정산 뒤 마지막으로 회수를 반영한 잔액';
