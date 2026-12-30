-- C 预留号段 V24（主分支尚未占用）：模拟支付渠道和十分钟有效的二维码会话。
ALTER TABLE payment_entry
    ADD COLUMN channel VARCHAR(16) NULL COMMENT '模拟支付渠道：WECHAT/ALIPAY/UNIONPAY';
ALTER TABLE payment_entry
    ADD CONSTRAINT chk_payment_entry_channel
        CHECK (channel IS NULL OR channel IN ('WECHAT','ALIPAY','UNIONPAY'));

CREATE TABLE payment_session (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    kind VARCHAR(16) NOT NULL,
    channel VARCHAR(16) NOT NULL,
    amount DECIMAL(12,2) NOT NULL,
    order_version INT NULL,
    bill_no VARCHAR(40) NULL,
    qr_token VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    expires_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    paid_at DATETIME(3) NULL,
    payment_entry_id BIGINT NULL,
    UNIQUE KEY uk_payment_session_token(qr_token),
    KEY idx_payment_session_order(order_id,user_id,status,id),
    CONSTRAINT fk_payment_session_order FOREIGN KEY(order_id) REFERENCES rental_order(id),
    CONSTRAINT fk_payment_session_user FOREIGN KEY(user_id) REFERENCES user_account(id),
    CONSTRAINT fk_payment_session_entry FOREIGN KEY(payment_entry_id) REFERENCES payment_entry(id),
    CHECK (kind IN ('INITIAL','BALANCE')),
    CHECK (channel IN ('WECHAT','ALIPAY','UNIONPAY')),
    CHECK (status IN ('PENDING','PAID','EXPIRED','CANCELLED')),
    CHECK (amount > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
