-- D 缺口补齐：验收时刻（整备后恢复可用）、换车交接凭证、历史行程还原、租后押金扣款流水。
ALTER TABLE handover
    ADD accepted_at DATETIME(3) NULL COMMENT '实际验收/入库时刻；整备完成（+prep_minutes）后车辆恢复可用';
UPDATE handover SET accepted_at = occurred_at WHERE accepted_at IS NULL;
ALTER TABLE handover DROP CHECK handover_chk_1;
ALTER TABLE handover ADD CONSTRAINT chk_handover_kind CHECK (`kind` IN ('OUT','IN','SWAP'));

ALTER TABLE order_change
    ADD old_start_at DATETIME(3) NULL COMMENT '申请前约定取车时刻（UTC）',
    ADD old_end_at DATETIME(3) NULL COMMENT '申请前约定归还时刻（UTC）',
    ADD old_return_store_id BIGINT NULL COMMENT '申请前还车店',
    ADD old_vehicle_id BIGINT NULL COMMENT '申请前车辆';

ALTER TABLE payment_entry DROP CHECK payment_entry_chk_2;
ALTER TABLE payment_entry ADD CONSTRAINT chk_payment_entry_kind
    CHECK (`kind` IN ('PAY','SUPPLEMENT','REFUND','FREEZE','WAIVE','RELEASE','DEDUCT'));
