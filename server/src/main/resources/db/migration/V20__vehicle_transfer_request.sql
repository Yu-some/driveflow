-- B 的车辆调拨申请：缺车门店发起 → 总部匹配并批准 → 调出店确认发车 → 调入店确认到店。
-- 保留原有 PENDING/COMPLETED/REJECTED 单车直接调度；新流程在同一张车辆流转表上增加中间状态。

CREATE TABLE vehicle_transfer_request (
    id BIGINT NOT NULL AUTO_INCREMENT,
    requesting_store_id BIGINT NOT NULL,
    model VARCHAR(60) NOT NULL,
    quantity INT NOT NULL,
    expected_arrival_at DATETIME(3) NOT NULL,
    reason VARCHAR(300) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    created_by BIGINT NOT NULL,
    reviewed_by BIGINT NULL,
    reviewed_at DATETIME(3) NULL,
    review_note VARCHAR(300) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_transfer_request_store_status (requesting_store_id, status),
    CONSTRAINT fk_transfer_request_store FOREIGN KEY (requesting_store_id) REFERENCES store (id),
    CONSTRAINT fk_transfer_request_creator FOREIGN KEY (created_by) REFERENCES user_account (id),
    CONSTRAINT fk_transfer_request_reviewer FOREIGN KEY (reviewed_by) REFERENCES user_account (id),
    CONSTRAINT transfer_request_qty_chk CHECK (quantity BETWEEN 1 AND 100),
    CONSTRAINT transfer_request_status_chk CHECK (status IN ('PENDING', 'APPROVED', 'COMPLETED', 'REJECTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

ALTER TABLE vehicle_transfer
    DROP CHECK vehicle_transfer_chk_1,
    ADD COLUMN request_id BIGINT NULL,
    ADD COLUMN dispatched_by BIGINT NULL,
    ADD COLUMN dispatched_at DATETIME(3) NULL,
    ADD COLUMN received_by BIGINT NULL,
    ADD COLUMN received_at DATETIME(3) NULL,
    ADD CONSTRAINT vehicle_transfer_chk_1 CHECK (
        from_store_id <> to_store_id
        AND status IN ('PENDING', 'COMPLETED', 'REJECTED', 'MATCHED', 'DISPATCHED')
    ),
    ADD CONSTRAINT fk_vehicle_transfer_request FOREIGN KEY (request_id) REFERENCES vehicle_transfer_request (id),
    ADD CONSTRAINT fk_vehicle_transfer_dispatcher FOREIGN KEY (dispatched_by) REFERENCES user_account (id),
    ADD CONSTRAINT fk_vehicle_transfer_receiver FOREIGN KEY (received_by) REFERENCES user_account (id),
    ADD KEY idx_vehicle_transfer_request (request_id);

-- 调拨在途车辆进入 TRANSFER，既不会继续被下单/报价，也会在车辆管理中显示“调拨中”。
ALTER TABLE vehicle
    DROP CHECK vehicle_chk_1,
    ADD CONSTRAINT vehicle_chk_1 CHECK (
        status IN ('DRAFT', 'LISTED', 'MAINTENANCE', 'OFFLINE', 'TRANSFER')
    );

ALTER TABLE vehicle_status_history
    DROP CHECK vehicle_status_history_chk_1,
    ADD CONSTRAINT vehicle_status_history_chk_1 CHECK (
        status IN ('DRAFT', 'LISTED', 'MAINTENANCE', 'OFFLINE', 'TRANSFER')
    );
