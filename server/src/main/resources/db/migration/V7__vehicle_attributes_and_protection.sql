-- 车辆选车属性：能源、挡位、行李空间。存量车辆按燃油自动挡、未知行李空间回填，不回写虚假数据。
ALTER TABLE vehicle
    ADD energy VARCHAR(12) NOT NULL DEFAULT 'PETROL' COMMENT '能源类型',
    ADD gearbox VARCHAR(12) NOT NULL DEFAULT 'AUTO' COMMENT '挡位',
    ADD luggage_l SMALLINT NOT NULL DEFAULT 0 COMMENT '行李空间（升）',
    ADD CHECK (energy IN ('PETROL', 'HYBRID', 'EV')),
    ADD CHECK (gearbox IN ('AUTO', 'MANUAL')),
    ADD CHECK (luggage_l BETWEEN 0 AND 2000);

-- 计价版本补充时分订单使用的尾段、超时、宽限与整备参数。旧版本按默认值继续可用。
ALTER TABLE pricing_version
    ADD hour_rate DECIMAL(10,2) NOT NULL DEFAULT 20.00 COMMENT '尾段每开始一小时',
    ADD overdue_hour_rate DECIMAL(10,2) NOT NULL DEFAULT 20.00 COMMENT '超时每开始一小时',
    ADD grace_minutes INT NOT NULL DEFAULT 30 COMMENT '还车宽限分钟',
    ADD prep_minutes INT NOT NULL DEFAULT 30 COMMENT '整备占用分钟',
    ADD prep_fee DECIMAL(10,2) NOT NULL DEFAULT 20.00 COMMENT '每单整备费',
    ADD CHECK (hour_rate > 0 AND overdue_hour_rate > 0),
    ADD CHECK (grace_minutes BETWEEN 0 AND 1440 AND prep_minutes BETWEEN 0 AND 1440),
    ADD CHECK (prep_fee >= 0);

-- 保障方案只追加版本，同一方案同时最多一个生效版本，停用后旧单仍按成交版本读取。
CREATE TABLE protection_plan_version (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `code` VARCHAR(16) NOT NULL COMMENT '方案编码',
    `name` VARCHAR(40) NOT NULL COMMENT '方案名称',
    `version_no` INT NOT NULL COMMENT '方案版本号',
    `daily_fee` DECIMAL(10,2) NOT NULL COMMENT '每日保障费',
    `deductible` DECIMAL(12,2) NOT NULL COMMENT '车辆损失免赔额',
    `terms` VARCHAR(300) NOT NULL COMMENT '条款摘要',
    `publisher_id` BIGINT NULL COMMENT '发布者',
    `retired_at` DATETIME(3) NULL COMMENT '停用时刻',
    active_code VARCHAR(16) GENERATED ALWAYS AS (IF(retired_at IS NULL, code, NULL)) STORED,
    FOREIGN KEY (`publisher_id`) REFERENCES user_account(id),
    UNIQUE KEY uk_protection_code_version (`code`, `version_no`),
    UNIQUE KEY uk_protection_active_code (active_code),
    CHECK (`code` IN ('BASIC', 'PREMIUM')),
    CHECK (`daily_fee` > 0 AND `deductible` >= 0),
    CHECK (`version_no` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
