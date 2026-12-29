-- C/D 自助取还与服务工单补充（C 预留号段 V26）：
-- 1) 订单级取车指引（取车店/总部在交车前填写具体车位，司机付款后可读）；
-- 2) 服务工单照片（单独 SERVICE_REQUEST 用途，私有，仅本人、订单授权门店和总部可读）。
CREATE TABLE order_pickup_guide (
    order_id BIGINT NOT NULL PRIMARY KEY,
    pickup_spot VARCHAR(120) NOT NULL,
    pickup_instructions VARCHAR(500) NULL,
    updated_by BIGINT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CONSTRAINT fk_order_pickup_guide_order FOREIGN KEY(order_id) REFERENCES rental_order(id) ON DELETE CASCADE,
    CONSTRAINT fk_order_pickup_guide_user FOREIGN KEY(updated_by) REFERENCES user_account(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE file_asset DROP CHECK chk_file_asset_scope;
ALTER TABLE file_asset ADD CONSTRAINT chk_file_asset_scope
    CHECK (scope IN ('VEHICLE','HANDOVER','LICENSE','SERVICE_REQUEST'));

CREATE TABLE service_request_photo (
    request_id BIGINT NOT NULL,
    file_id BIGINT NOT NULL,
    PRIMARY KEY(request_id, file_id),
    CONSTRAINT fk_service_request_photo_request FOREIGN KEY(request_id) REFERENCES service_request(id) ON DELETE CASCADE,
    CONSTRAINT fk_service_request_photo_file FOREIGN KEY(file_id) REFERENCES file_asset(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
