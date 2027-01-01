-- 租后赔偿补款复用模拟收银台二维码：payment_session 增加 CASE 类型并关联具体租后事项。
ALTER TABLE payment_session
    DROP CHECK payment_session_chk_1;
ALTER TABLE payment_session
    ADD CONSTRAINT payment_session_chk_1 CHECK (kind IN ('INITIAL','BALANCE','CASE'));
ALTER TABLE payment_session
    ADD COLUMN case_id BIGINT NULL AFTER bill_no,
    ADD CONSTRAINT fk_payment_session_case FOREIGN KEY (case_id) REFERENCES after_rental_case(id);
