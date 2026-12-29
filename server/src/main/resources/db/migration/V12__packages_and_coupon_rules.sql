-- B5 套餐与优惠规则（演示参数，运营可改）。优惠叠加次序固定为：长租档位折扣 → 套餐折扣 → 优惠券抵扣。
-- 版本号排在 A 的 V8/V9、D 的 V10 之后，本迁移使用 V12。
CREATE TABLE rental_package (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(24) NOT NULL,
    name VARCHAR(60) NOT NULL,
    min_days INT NOT NULL COMMENT '所需完整日数下限',
    discount_rate DECIMAL(5,4) NOT NULL COMMENT '在长租折扣后的租金上再乘的折扣率',
    stack_order INT NOT NULL DEFAULT 10 COMMENT '叠加次序，数值小者先算',
    active BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_package_code (code),
    CHECK (min_days >= 1 AND discount_rate > 0 AND discount_rate <= 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO rental_package(code,name,min_days,discount_rate,stack_order,active) VALUES
 ('WEEK','周租套餐',7,0.9800,10,TRUE),
 ('MONTH','月租套餐',30,0.9600,20,TRUE);

CREATE TABLE coupon_rule (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(32) NOT NULL,
    name VARCHAR(60) NOT NULL,
    kind VARCHAR(8) NOT NULL COMMENT 'AMOUNT 立减金额 / RATE 租金折扣率',
    value DECIMAL(12,4) NOT NULL,
    min_spend DECIMAL(12,2) NOT NULL DEFAULT 0 COMMENT '租金类费用门槛',
    max_discount DECIMAL(12,2) NULL COMMENT '折扣率券的封顶减免',
    stack_order INT NOT NULL DEFAULT 30,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    valid_from DATETIME(3) NULL,
    valid_until DATETIME(3) NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_coupon_code (code),
    CHECK (kind IN ('AMOUNT','RATE')),
    CHECK (value > 0 AND min_spend >= 0 AND (max_discount IS NULL OR max_discount >= 0)),
    CHECK (valid_from IS NULL OR valid_until IS NULL OR valid_until > valid_from)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO coupon_rule(code,name,kind,value,min_spend,max_discount,stack_order,active) VALUES
 ('NEW100','新客立减 100 元','AMOUNT',100.0000,500.00,NULL,30,TRUE),
 ('RENT95','租金 95 折券','RATE',0.9500,300.00,200.00,30,TRUE);
