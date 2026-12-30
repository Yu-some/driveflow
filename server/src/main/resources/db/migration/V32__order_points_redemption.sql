-- 积分抵扣订单占用：仅记录本单使用的积分与抵扣金额。
-- 可用积分 = loyalty_point_entry 累计发放 - 本表 HELD/USED 占用；取消、拒绝、过期返还，结算核销。
CREATE TABLE order_point_redemption (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL UNIQUE,
    user_id BIGINT NOT NULL,
    points INT NOT NULL,
    discount_amount DECIMAL(12,2) NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'HELD',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    used_at DATETIME(3) NULL,
    released_at DATETIME(3) NULL,
    KEY idx_point_redemption_user_status (user_id, status),
    CONSTRAINT fk_point_redemption_order FOREIGN KEY (order_id) REFERENCES rental_order(id),
    CONSTRAINT fk_point_redemption_user FOREIGN KEY (user_id) REFERENCES user_account(id),
    CONSTRAINT chk_point_redemption_points CHECK (points > 0 AND MOD(points, 10000) = 0),
    CONSTRAINT chk_point_redemption_discount CHECK (discount_amount > 0),
    CONSTRAINT chk_point_redemption_status CHECK (status IN ('HELD', 'USED', 'RELEASED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
