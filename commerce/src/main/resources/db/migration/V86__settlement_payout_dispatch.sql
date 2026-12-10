-- 정산 지급 지시를 share group consumer 로 보낼 때 쓰는 선점 표(#559, ADR-094).
--
-- <b>왜 settlements 에 컬럼을 더하지 않고 표를 따로 두나</b>
--   지급 지시는 kafka 프로파일에서만 켜는 경로다. 기본 경로(어드민 확정)는 이 표를 읽지 않는다.
--   settlements.status 는 MySQL ENUM 이라 값을 늘리면 제약을 함께 바꿔야 하는데(V52), 지시 진행 상태는
--   지급 확정과 다른 축이라 그 ENUM 에 섞지 않는다. 지급 확정은 지금처럼 거래내역 대사가 한다.
--
-- <b>fencing_token</b>
--   share group 프로토콜에는 fencing 이 없다(#553). 그래서 token 은 이 행이 만든다. 시도를 시작할 때마다
--   1씩 올리고, 은행은 같은 reference 에 대해 본 것보다 작은 token 을 거절한다.
--
-- <b>status</b>
--   REQUESTED = 지급일이 되어 이벤트를 냈다. CLAIMED = 누군가 시도를 시작했다. SENT = 은행이 지시를 받았다.
--   CLAIMED 로 남은 행을 넘겨받는 쪽은 앞 시도의 결과를 모르므로 은행에 reference 로 먼저 조회한다(ADR-092 L7).

CREATE TABLE settlement_payout_dispatch (
    settlement_id          BIGINT       NOT NULL PRIMARY KEY,
    instruction_reference  VARCHAR(100) NOT NULL COMMENT 'settlements.payout_instruction_reference. 은행 조회 키',
    status                 VARCHAR(16)  NOT NULL,
    fencing_token          BIGINT       NOT NULL DEFAULT 0 COMMENT '시도마다 1씩 오른다. 은행이 작은 값을 거절한다',
    owner                  VARCHAR(100) NULL COMMENT '마지막으로 선점한 consumer',
    lease_until            DATETIME(6)  NULL COMMENT '이 시각까지 다른 consumer 는 넘겨받지 않는다',
    attempts               INT          NOT NULL DEFAULT 0,
    bank_reference         VARCHAR(100) NULL,
    requested_at           DATETIME(6)  NOT NULL,
    sent_at                DATETIME(6)  NULL,
    CONSTRAINT fk_payout_dispatch_settlement FOREIGN KEY (settlement_id) REFERENCES settlements (id),
    CONSTRAINT uk_payout_dispatch_reference UNIQUE (instruction_reference),
    CONSTRAINT ck_payout_dispatch_status CHECK (status IN ('REQUESTED', 'CLAIMED', 'SENT'))
);
