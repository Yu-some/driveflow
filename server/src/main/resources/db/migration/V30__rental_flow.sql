ALTER TABLE rental_order ADD legacy_cashier BOOLEAN NOT NULL DEFAULT FALSE;
UPDATE rental_order o SET legacy_cashier=TRUE WHERE start_at IS NULL
 AND NOT EXISTS (SELECT 1 FROM payment_entry p WHERE p.order_id=o.id);
ALTER TABLE self_handover ADD submitted_vehicle BIGINT NULL, ADD submitted_version INT NULL;
ALTER TABLE return_appointment DROP INDEX uk_active_return,
 ADD UNIQUE KEY uk_return_per_state(active_order,status);
ALTER TABLE after_rental_case DROP CHECK after_rental_case_chk_2,
 ADD CONSTRAINT chk_case_state CHECK (status IN ('OPEN','CONFIRMED','DISPUTED','DUE','PAID','DEDUCTED','WAIVED')),
 ADD outstanding DECIMAL(12,2) NOT NULL DEFAULT 0,
 ADD response_note VARCHAR(300), ADD responded_at DATETIME(3), ADD decision_note VARCHAR(300),
 ADD paid_at DATETIME(3);
ALTER TABLE payment_entry DROP CHECK chk_payment_entry_kind,
 ADD CONSTRAINT chk_rental_payment_kind CHECK (kind IN ('PAY','SUPPLEMENT','REFUND','FREEZE','WAIVE','RELEASE','DEDUCT','CASE_PAY'));
