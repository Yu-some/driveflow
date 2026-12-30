-- 调拨车辆在总部批准后进入“待入库”，经调入店检查并记录车辆状态后才正式入库。
-- 保留 TRANSFER 作为 V20 分支数据的兼容值，并将已存在的 TRANSFER 记录转换为 PENDING_INBOUND。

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

ALTER TABLE vehicle_transfer
    ADD COLUMN inbound_status VARCHAR(16) NULL,
    ADD COLUMN inspection_note VARCHAR(300) NULL,
    ADD CONSTRAINT vehicle_transfer_inbound_status_chk CHECK (
        inbound_status IS NULL OR inbound_status IN ('LISTED', 'MAINTENANCE', 'OFFLINE')
    );

UPDATE vehicle SET status='PENDING_INBOUND' WHERE status='TRANSFER';
UPDATE vehicle_status_history SET status='PENDING_INBOUND' WHERE status='TRANSFER';
