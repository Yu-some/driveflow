-- C 消息号段 V25（V16–V19 留给 A、V20–V23 B、V24–V27 C）：C2 版本化到期提醒。
-- 同一订单版本、同种提醒只生成一条；变更生效递增 order_version 后可按新截止重新提醒。
CREATE TABLE order_reminder (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    order_version INT NOT NULL,
    kind VARCHAR(16) NOT NULL,
    event_id BIGINT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_order_reminder_order_version_kind (order_id, order_version, kind),
    KEY idx_order_reminder_event (event_id),
    CONSTRAINT fk_order_reminder_order FOREIGN KEY (order_id) REFERENCES rental_order(id) ON DELETE CASCADE,
    CONSTRAINT chk_order_reminder_kind CHECK (kind IN ('DUE_SOON', 'OVERDUE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
