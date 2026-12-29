-- D2 剩余：交接油电读数；结算记录应收/净已付/差额（旧单为空，保持原口径）。
ALTER TABLE handover ADD energy_level VARCHAR(8) NULL COMMENT '出入车油量/电量读数，如 65%';
ALTER TABLE settlement
    ADD receivable_amount DECIMAL(12,2) NULL COMMENT '最终应收（租金+异地费+冻结补收）',
    ADD net_paid_amount DECIMAL(12,2) NULL COMMENT '结算时净已付（不含押金）',
    ADD balance_amount DECIMAL(12,2) NULL COMMENT '差额：正数应补、负数应退，结清后为零';
ALTER TABLE store
    ADD self_checkout BOOLEAN NOT NULL DEFAULT FALSE COMMENT '支持自助取车',
    ADD self_return BOOLEAN NOT NULL DEFAULT FALSE COMMENT '支持自助还车';

-- D3 自助交接申请：仅提交材料，不直接释放车辆；复核通过才生成正式交接凭证。
CREATE TABLE self_handover (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    order_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    store_id BIGINT NOT NULL,
    `kind` VARCHAR(12) NOT NULL COMMENT 'CHECKOUT 取车 / RETURN 归还',
    `status` VARCHAR(16) NOT NULL COMMENT 'PENDING_REVIEW/APPROVED/REJECTED/CANCELLED',
    submitted_at DATETIME(3) NOT NULL COMMENT '用户提交时刻（计费截止与解锁依据）',
    mileage_km INT NOT NULL,
    energy_level VARCHAR(8) NULL,
    condition_note VARCHAR(500) NOT NULL,
    parking_spot VARCHAR(80) NULL,
    photo_ids JSON NOT NULL,
    reject_reason VARCHAR(300) NULL,
    reviewer_id BIGINT NULL,
    reviewed_at DATETIME(3) NULL,
    handover_id BIGINT NULL,
    KEY idx_self_handover_order (order_id, id),
    KEY idx_self_handover_status (status, id),
    FOREIGN KEY (order_id) REFERENCES rental_order(id),
    FOREIGN KEY (user_id) REFERENCES user_account(id),
    FOREIGN KEY (store_id) REFERENCES store(id),
    FOREIGN KEY (reviewer_id) REFERENCES user_account(id),
    FOREIGN KEY (handover_id) REFERENCES handover(id),
    CHECK (`kind` IN ('CHECKOUT','RETURN')),
    CHECK (`status` IN ('PENDING_REVIEW','APPROVED','REJECTED','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- D4 发票申请（模拟）。
CREATE TABLE invoice_request (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    order_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    title VARCHAR(80) NOT NULL,
    tax_no VARCHAR(40) NULL,
    amount DECIMAL(12,2) NOT NULL,
    `status` VARCHAR(12) NOT NULL DEFAULT 'PENDING',
    reason VARCHAR(300) NULL,
    operator_id BIGINT NULL,
    decided_at DATETIME(3) NULL,
    KEY idx_invoice_order (order_id, id),
    FOREIGN KEY (order_id) REFERENCES rental_order(id),
    FOREIGN KEY (user_id) REFERENCES user_account(id),
    FOREIGN KEY (operator_id) REFERENCES user_account(id),
    CHECK (`status` IN ('PENDING','ISSUED','REJECTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- D5 租后事项（车损、违章等）：单独记账，模拟扣款保留原因、凭证与经办人。
CREATE TABLE after_rental_case (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    order_id BIGINT NOT NULL,
    `type` VARCHAR(12) NOT NULL COMMENT 'DAMAGE 车损 / VIOLATION 违章 / OTHER 其他',
    `status` VARCHAR(12) NOT NULL COMMENT 'OPEN/DEDUCTED/WAIVED',
    amount DECIMAL(12,2) NOT NULL DEFAULT 0,
    reason VARCHAR(300) NOT NULL,
    evidence_file_id BIGINT NULL,
    handover_id BIGINT NULL,
    service_request_id BIGINT NULL,
    operator_id BIGINT NOT NULL,
    reviewer_id BIGINT NULL,
    decided_at DATETIME(3) NULL,
    KEY idx_after_rental_order (order_id, id),
    FOREIGN KEY (order_id) REFERENCES rental_order(id),
    FOREIGN KEY (evidence_file_id) REFERENCES file_asset(id),
    FOREIGN KEY (handover_id) REFERENCES handover(id),
    FOREIGN KEY (service_request_id) REFERENCES service_request(id),
    FOREIGN KEY (operator_id) REFERENCES user_account(id),
    FOREIGN KEY (reviewer_id) REFERENCES user_account(id),
    CHECK (`type` IN ('DAMAGE','VIOLATION','OTHER')),
    CHECK (`status` IN ('OPEN','DEDUCTED','WAIVED')),
    CHECK (amount >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
