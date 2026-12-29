-- 下一版 T18 模拟收银台：资金流水（业务规则「模拟支付、押金与退款」）
-- 约定：金额为正、DECIMAL(12,2)；时间按 UTC 保存；business_key 唯一保证同一业务动作重试复用流水。
CREATE TABLE payment_entry (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    order_id BIGINT NOT NULL,
    business_key VARCHAR(96) NOT NULL COMMENT '业务动作键：订单+阶段+账单，唯一',
    kind VARCHAR(16) NOT NULL COMMENT 'PAY 首付 / SUPPLEMENT 补款 / REFUND 退款 / FREEZE 押金冻结 / RELEASE 押金解冻',
    amount DECIMAL(12,2) NOT NULL COMMENT '流水金额，恒为正',
    status VARCHAR(12) NOT NULL COMMENT 'SUCCESS 成功 / FAILED 失败',
    source_entry_id BIGINT NULL COMMENT '退款或解冻引用的原流水',
    bill_no VARCHAR(40) NULL COMMENT '关联账单号，未冻结账单时为空',
    failure_reason VARCHAR(200) NULL COMMENT '失败摘要',
    operator_id BIGINT NOT NULL,
    succeeded_at DATETIME(3) NULL,
    FOREIGN KEY (order_id) REFERENCES rental_order(id),
    FOREIGN KEY (source_entry_id) REFERENCES payment_entry(id),
    FOREIGN KEY (operator_id) REFERENCES user_account(id),
    UNIQUE KEY uk_payment_entry_business_key (business_key),
    KEY idx_payment_entry_order (order_id, id),
    KEY idx_payment_entry_kind_status (kind, status),
    CHECK (amount > 0),
    CHECK (kind IN ('PAY','SUPPLEMENT','REFUND','FREEZE','RELEASE')),
    CHECK (status IN ('SUCCESS','FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;