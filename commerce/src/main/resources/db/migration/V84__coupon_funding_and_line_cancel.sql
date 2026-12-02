-- 쿠폰 비용 부담 주체와 쿠폰 주문의 줄 단위 취소(#509, ADR-089).
--
-- <b>왜 주문에 쿠폰 조건을 복사해 두나</b>
--   환불과 정산은 주문 당시의 거래 사실을 읽어야 한다. 취소하는 날의 쿠폰 설정(할인액, 문턱,
--   부담 비율)으로 다시 계산하면 그사이 바뀐 설정이 과거 거래에 섞인다. 그래서 coupons 는
--   "지금 발급할 수 있는 조건"이고, orders 의 coupon_* 는 "이 주문이 받은 조건"이다.
--
-- <b>왜 줄마다 할인과 플랫폼 몫을 적나</b>
--   같은 할인이라도 누가 냈느냐에 따라 판매자 지급액이 다르다. 플랫폼 부담분은 고객이 내지 않았지만
--   판매자가 받아야 할 돈이고, 판매자 부담분은 판매자 매출에서 빠진다. 줄 단위로 취소하면 그 줄의
--   몫만 빠져야 하므로 합계가 아니라 줄마다 적는다. 판매자 몫 = coupon_discount - platform_funded_discount.

CREATE TABLE coupons (
    id                 BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    code               VARCHAR(40)  NOT NULL,
    discount_amount    BIGINT       NOT NULL COMMENT '정액 할인(원)',
    min_order_amount   BIGINT       NOT NULL COMMENT '쿠폰 문턱. 상품 합계가 이 이상일 때만 쓴다',
    platform_share_bps INT          NOT NULL COMMENT '플랫폼 부담 비율(bp). 10000 = 플랫폼 전액, 0 = 판매자 전액',
    active             BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at         DATETIME(6)  NOT NULL,
    CONSTRAINT uk_coupons_code UNIQUE (code),
    CONSTRAINT ck_coupons_discount CHECK (discount_amount > 0),
    CONSTRAINT ck_coupons_min_order CHECK (min_order_amount >= 0),
    CONSTRAINT ck_coupons_share CHECK (platform_share_bps BETWEEN 0 AND 10000)
);

-- 판매자. 지금까지의 상품은 전부 플랫폼 직판이다(V49 의 플랫폼 판매자 id 1).
ALTER TABLE products
    ADD COLUMN seller_id BIGINT NOT NULL DEFAULT 1 COMMENT '파는 쪽. 1 = 플랫폼 직판';

-- 한 주문은 한 판매자만 담는다. 정산 항목이 결제 한 건당 한 행이라 판매자를 섞으면 나눌 수 없다.
ALTER TABLE orders
    ADD COLUMN seller_id                 BIGINT      NOT NULL DEFAULT 1 COMMENT '이 주문의 판매자(줄과 같다)',
    ADD COLUMN coupon_code               VARCHAR(40) NULL COMMENT '쓴 쿠폰. 없으면 NULL',
    ADD COLUMN coupon_discount           BIGINT      NOT NULL DEFAULT 0 COMMENT '주문 시점 할인액',
    ADD COLUMN coupon_min_order_amount   BIGINT      NOT NULL DEFAULT 0 COMMENT '주문 시점 쿠폰 문턱',
    ADD COLUMN coupon_platform_share_bps INT         NOT NULL DEFAULT 0 COMMENT '주문 시점 플랫폼 부담 비율',
    ADD COLUMN coupon_voided             BOOLEAN     NOT NULL DEFAULT FALSE COMMENT '줄 취소로 문턱이 깨져 할인을 회수했나',
    ADD COLUMN coupon_seq                INT         NOT NULL DEFAULT 0 COMMENT '쿠폰 몫이 바뀐 횟수. 정산이 순서를 가린다',
    ADD COLUMN line_cancel_started_at    DATETIME(6) NULL COMMENT '줄 취소 진행 표식. 카드 취소 전에 같은 주문의 줄 취소를 하나로 줄 세운다';

ALTER TABLE order_items
    ADD COLUMN seller_id                BIGINT      NOT NULL DEFAULT 1 COMMENT '주문 시점 판매자 스냅샷',
    ADD COLUMN coupon_discount          BIGINT      NOT NULL DEFAULT 0 COMMENT '이 줄에 안분된 할인',
    ADD COLUMN platform_funded_discount BIGINT      NOT NULL DEFAULT 0 COMMENT '그중 플랫폼 부담분',
    ADD COLUMN canceled_at              DATETIME(6) NULL COMMENT '줄 단위 취소 시각';

-- 데모 쿠폰 셋. 부담 주체만 다르고 할인액과 문턱은 같다.
INSERT INTO coupons (code, discount_amount, min_order_amount, platform_share_bps, active, created_at) VALUES
    ('PLATFORM3000', 3000, 30000, 10000, TRUE, NOW(6)),
    ('SELLER3000',   3000, 30000,     0, TRUE, NOW(6)),
    ('SHARED3000',   3000, 30000,  6000, TRUE, NOW(6));
