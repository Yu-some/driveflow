-- C5 轻量会员能力：收藏、已结算订单评价及按实收整数元发放的一次性积分。
CREATE TABLE vehicle_favorite (
    user_id BIGINT NOT NULL,
    vehicle_id BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY(user_id,vehicle_id),
    CONSTRAINT fk_favorite_user FOREIGN KEY(user_id) REFERENCES user_account(id),
    CONSTRAINT fk_favorite_vehicle FOREIGN KEY(vehicle_id) REFERENCES vehicle(id)
);

CREATE TABLE order_review (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL UNIQUE,
    user_id BIGINT NOT NULL,
    vehicle_id BIGINT NOT NULL,
    rating INT NOT NULL,
    content VARCHAR(500) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_order_review_vehicle(vehicle_id,id),
    CONSTRAINT fk_review_order FOREIGN KEY(order_id) REFERENCES rental_order(id),
    CONSTRAINT fk_review_user FOREIGN KEY(user_id) REFERENCES user_account(id),
    CONSTRAINT fk_review_vehicle FOREIGN KEY(vehicle_id) REFERENCES vehicle(id),
    CHECK (rating BETWEEN 1 AND 5)
);

CREATE TABLE loyalty_point_entry (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL UNIQUE,
    points INT NOT NULL,
    reason VARCHAR(120) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_point_entry_user(user_id,id),
    CONSTRAINT fk_point_user FOREIGN KEY(user_id) REFERENCES user_account(id),
    CONSTRAINT fk_point_order FOREIGN KEY(order_id) REFERENCES rental_order(id),
    CHECK (points > 0)
);
