-- B 的车辆调入申请与调拨流程：整车调拨在一个迁移内完成，使用 B 预留的 V22 号段。
-- 流程：缺车门店申请 → 总部匹配批准（车辆待入库）→ 调出店确认发车
--      → 调入店确认到店（车辆仍待入库）→ 调入店检查并记录车辆状态后入库。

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

-- 逐车流转：发车、确认到店和检查入库分别记录确认人/时间。
ALTER TABLE vehicle_transfer
    DROP CHECK vehicle_transfer_chk_1,
    ADD COLUMN request_id BIGINT NULL,
    ADD COLUMN dispatched_by BIGINT NULL,
    ADD COLUMN dispatched_at DATETIME(3) NULL,
    ADD COLUMN arrived_by BIGINT NULL,
    ADD COLUMN arrived_at DATETIME(3) NULL,
    ADD COLUMN received_by BIGINT NULL,
    ADD COLUMN received_at DATETIME(3) NULL,
    ADD COLUMN inbound_status VARCHAR(16) NULL,
    ADD COLUMN inspection_note VARCHAR(300) NULL,
    ADD CONSTRAINT vehicle_transfer_chk_1 CHECK (
        from_store_id <> to_store_id
        AND status IN ('PENDING', 'COMPLETED', 'REJECTED', 'MATCHED', 'DISPATCHED', 'ARRIVED')
    ),
    ADD CONSTRAINT vehicle_transfer_inbound_status_chk CHECK (
        inbound_status IS NULL OR inbound_status IN ('LISTED', 'MAINTENANCE', 'OFFLINE')
    ),
    ADD CONSTRAINT fk_vehicle_transfer_request FOREIGN KEY (request_id) REFERENCES vehicle_transfer_request (id),
    ADD CONSTRAINT fk_vehicle_transfer_dispatcher FOREIGN KEY (dispatched_by) REFERENCES user_account (id),
    ADD CONSTRAINT fk_vehicle_transfer_arrived_by FOREIGN KEY (arrived_by) REFERENCES user_account (id),
    ADD CONSTRAINT fk_vehicle_transfer_receiver FOREIGN KEY (received_by) REFERENCES user_account (id),
    ADD KEY idx_vehicle_transfer_request (request_id);

-- 总部批准后车辆进入待入库；原有 TRANSFER 仅作为旧版兼容值保留。
ALTER TABLE vehicle
    DROP CHECK vehicle_chk_1,
    ADD CONSTRAINT vehicle_chk_1 CHECK (
        status IN ('DRAFT', 'LISTED', 'MAINTENANCE', 'OFFLINE', 'TRANSFER', 'PENDING_INBOUND')
    );

ALTER TABLE vehicle_status_history
    DROP CHECK vehicle_status_history_chk_1,
    ADD CONSTRAINT vehicle_status_history_chk_1 CHECK (
        status IN ('DRAFT', 'LISTED', 'MAINTENANCE', 'OFFLINE', 'TRANSFER', 'PENDING_INBOUND')
    );

-- 若运行环境已存在旧版 TRANSFER 车辆/历史，统一转换为 PENDING_INBOUND。
UPDATE vehicle SET status='PENDING_INBOUND' WHERE status='TRANSFER';
UPDATE vehicle_status_history SET status='PENDING_INBOUND' WHERE status='TRANSFER';
