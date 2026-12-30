-- C 预留号段 V27：明确区分历史自然日旧单与新单的驾驶资格校验路径。
-- 只豁免本迁移执行前已存在的无 start_at 自然日订单；新建自然日订单默认 FALSE，
-- 交车时与时分订单统一执行驾驶证资格校验。
ALTER TABLE rental_order
    ADD COLUMN license_check_exempt BOOLEAN NOT NULL DEFAULT FALSE
        COMMENT '迁移前历史自然日单的驾驶资格兼容标记；新单默认 FALSE';
UPDATE rental_order SET license_check_exempt = TRUE WHERE start_at IS NULL;
