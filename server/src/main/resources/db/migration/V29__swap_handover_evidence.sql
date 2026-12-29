-- V29 交接补充：正常出还车仍各只有一张凭证，故障换车可按变更单逐次记录。
ALTER TABLE order_change ADD COLUMN swap_evidence JSON NULL;
ALTER TABLE handover
    ADD COLUMN swap_change_id BIGINT NULL,
    ADD COLUMN handover_occurrence BIGINT GENERATED ALWAYS AS (COALESCE(swap_change_id, 0)) STORED,
    DROP INDEX uk_handover_order_id_kind,
    ADD UNIQUE KEY uk_handover_order_kind_occurrence (order_id, kind, handover_occurrence),
    ADD CONSTRAINT fk_handover_swap_change FOREIGN KEY (swap_change_id) REFERENCES order_change(id),
    ADD CONSTRAINT chk_handover_swap_change CHECK (swap_change_id IS NULL OR kind='SWAP');
