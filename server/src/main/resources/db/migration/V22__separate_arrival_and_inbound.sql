-- 将车辆调拨的“确认到店”和“检查入库”拆分为两个独立动作。
-- 逐车流转状态增加 ARRIVED（已确认到店、待检查入库），并记录到店确认人和时间。
-- received_by/received_at 继续表示检查入库确认，moved_at 在确认入库时填写。

ALTER TABLE vehicle_transfer
    DROP CHECK vehicle_transfer_chk_1,
    ADD COLUMN arrived_by BIGINT NULL,
    ADD COLUMN arrived_at DATETIME(3) NULL,
    ADD CONSTRAINT vehicle_transfer_chk_1 CHECK (
        from_store_id <> to_store_id
        AND status IN ('PENDING', 'COMPLETED', 'REJECTED', 'MATCHED', 'DISPATCHED', 'ARRIVED')
    ),
    ADD CONSTRAINT fk_vehicle_transfer_arrived_by FOREIGN KEY (arrived_by) REFERENCES user_account (id);

-- V21 合并动作产生的已完成记录没有单独的到店确认记录，用原确认人/时间去重填，保证历史可追溯。
UPDATE vehicle_transfer
   SET arrived_by = received_by,
       arrived_at = received_at
 WHERE request_id IS NOT NULL
   AND status = 'COMPLETED'
   AND arrived_by IS NULL
   AND received_by IS NOT NULL;
