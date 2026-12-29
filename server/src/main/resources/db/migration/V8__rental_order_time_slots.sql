-- T16 时分预约：约定取车/归还时刻（UTC 存储）。旧自然日单两列保持 NULL，不回填虚构时刻。
ALTER TABLE rental_order
    ADD COLUMN start_at DATETIME(3) NULL COMMENT '约定取车时刻（UTC）' AFTER start_date,
    ADD COLUMN end_at DATETIME(3) NULL COMMENT '约定归还时刻（UTC）' AFTER start_at,
    ADD COLUMN order_version INT NOT NULL DEFAULT 1 COMMENT '订单版本，变更生效时递增' AFTER end_at;

-- 原 DATEDIFF 1..90 只允许自然日；时分单允许同日取还，须按两条计费路径分别约束。
ALTER TABLE rental_order DROP CHECK rental_order_chk_2;

ALTER TABLE rental_order
    ADD CONSTRAINT chk_rental_order_term CHECK (
        (start_at IS NULL AND end_at IS NULL AND DATEDIFF(end_date, start_date) BETWEEN 1 AND 90)
        OR (start_at IS NOT NULL AND end_at IS NOT NULL
            AND TIMESTAMPDIFF(MINUTE, start_at, end_at) BETWEEN 30 AND 129600)
    );

CREATE INDEX idx_rental_order_timed ON rental_order (vehicle_id, status, start_at, end_at);
