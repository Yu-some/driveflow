-- C5 用户券包：每位普通用户每种券规则限领一张，订单占用时 HELD，核销后 USED，取消/拒绝/过期返还 AVAILABLE。
-- 券规则由 B 的 coupon_rule 维护；订单金额、门槛、有效期与叠加仍以 B 的 PromotionPricing 为准。
CREATE TABLE user_coupon (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    coupon_rule_id BIGINT NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'AVAILABLE',
    order_id BIGINT NULL,
    claimed_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    held_at DATETIME(3) NULL,
    used_at DATETIME(3) NULL,
    UNIQUE KEY uk_user_coupon_user_rule (user_id, coupon_rule_id),
    UNIQUE KEY uk_user_coupon_order (order_id),
    KEY idx_user_coupon_user_status (user_id, status),
    CONSTRAINT fk_user_coupon_user FOREIGN KEY (user_id) REFERENCES user_account(id),
    CONSTRAINT fk_user_coupon_rule FOREIGN KEY (coupon_rule_id) REFERENCES coupon_rule(id),
    CONSTRAINT fk_user_coupon_order FOREIGN KEY (order_id) REFERENCES rental_order(id),
    CONSTRAINT chk_user_coupon_status CHECK (status IN ('AVAILABLE', 'HELD', 'USED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
