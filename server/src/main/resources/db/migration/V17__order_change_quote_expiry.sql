-- V17 extends the order change schema from V9.
ALTER TABLE order_change
    ADD COLUMN quote_valid_until DATETIME(3) NULL COMMENT 'Server-issued quote deadline in UTC',
    ADD KEY idx_order_change_tasks (`kind`, `status`, created_at);

-- Existing requests were already submitted. Use their submission time as the first known deadline.
UPDATE order_change
   SET quote_valid_until = DATE_ADD(created_at, INTERVAL 15 MINUTE)
 WHERE `status` = 'PENDING' AND `kind` IN ('MODIFY', 'EXTEND');

CREATE TABLE order_change_quote (
    token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    order_id BIGINT NOT NULL,
    order_version INT NOT NULL,
    `kind` VARCHAR(12) NOT NULL,
    price_fingerprint CHAR(64) NOT NULL,
    release_appointments VARCHAR(200) NOT NULL,
    valid_until DATETIME(3) NOT NULL,
    KEY idx_order_change_quote_order (order_id),
    KEY idx_order_change_quote_expiry (valid_until),
    CONSTRAINT fk_change_quote_order FOREIGN KEY (order_id) REFERENCES rental_order(id) ON DELETE CASCADE,
    CHECK (`kind` IN ('MODIFY', 'EXTEND'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
