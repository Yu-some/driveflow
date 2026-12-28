CREATE TABLE store (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    city VARCHAR(40) NOT NULL,
    name VARCHAR(80) NOT NULL UNIQUE,
    address VARCHAR(160) NOT NULL,
    phone VARCHAR(24) NOT NULL,
    open_hour INT NOT NULL DEFAULT 9,
    close_hour INT NOT NULL DEFAULT 18,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CHECK (open_hour >= 0 AND open_hour < close_hour AND close_hour <= 24)
);

-- 保留原单店记录的业务归属。其余网点仅在演示或测试环境加载。
INSERT INTO store(id,city,name,address,phone)
VALUES (1,'天津','天津中心店','和平区示范路 1 号','022-00000001');

CREATE TABLE store_time_slot (
    store_id BIGINT NOT NULL,
    start_hour INT NOT NULL,
    capacity INT NOT NULL DEFAULT 3,
    PRIMARY KEY(store_id,start_hour),
    FOREIGN KEY(store_id) REFERENCES store(id),
    CHECK (start_hour BETWEEN 0 AND 23 AND capacity BETWEEN 0 AND 100)
);
INSERT INTO store_time_slot(store_id,start_hour)
SELECT s.id,h.n FROM store s CROSS JOIN
    (SELECT 9 n UNION ALL SELECT 10 UNION ALL SELECT 11 UNION ALL SELECT 12 UNION ALL SELECT 13
    UNION ALL SELECT 14 UNION ALL SELECT 15 UNION ALL SELECT 16 UNION ALL SELECT 17) h;

CREATE TABLE relocation_fee_rule (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    local_fee DECIMAL(10,2) NOT NULL,
    remote_fee DECIMAL(10,2) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CHECK (local_fee >= 0 AND remote_fee >= 0)
);
INSERT INTO relocation_fee_rule(local_fee,remote_fee) VALUES (50,200);

ALTER TABLE user_account ADD store_id BIGINT NULL, ADD FOREIGN KEY(store_id) REFERENCES store(id),
    ADD CHECK (store_id IS NULL OR role='ADMIN');
ALTER TABLE vehicle ADD home_store_id BIGINT NOT NULL DEFAULT 1, ADD current_store_id BIGINT NOT NULL DEFAULT 1,
    ADD FOREIGN KEY(home_store_id) REFERENCES store(id), ADD FOREIGN KEY(current_store_id) REFERENCES store(id);
ALTER TABLE rental_order ADD pickup_store_id BIGINT NOT NULL DEFAULT 1,
    ADD return_store_id BIGINT NOT NULL DEFAULT 1, ADD relocation_fee DECIMAL(10,2) NOT NULL DEFAULT 0,
    ADD FOREIGN KEY(pickup_store_id) REFERENCES store(id), ADD FOREIGN KEY(return_store_id) REFERENCES store(id),
    ADD CHECK (relocation_fee >= 0);
ALTER TABLE handover ADD store_id BIGINT NOT NULL DEFAULT 1, ADD FOREIGN KEY(store_id) REFERENCES store(id);
ALTER TABLE settlement ADD relocation_fee DECIMAL(10,2) NOT NULL DEFAULT 0,
    ADD fee_adjustment DECIMAL(10,2) NOT NULL DEFAULT 0, ADD CHECK (relocation_fee >= 0);

UPDATE rental_order
SET quote_snapshot=JSON_INSERT(quote_snapshot, '$.pickupStoreId', pickup_store_id,
    '$.returnStoreId', return_store_id, '$.relocationFee', '0.00');

CREATE TABLE return_appointment (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    store_id BIGINT NOT NULL,
    appointment_date DATE NOT NULL,
    start_hour INT NOT NULL,
    abnormal BOOLEAN NOT NULL,
    note VARCHAR(300) NOT NULL,
    fee DECIMAL(10,2) NOT NULL,
    status VARCHAR(12) NOT NULL,
    reason VARCHAR(300),
    reviewer_id BIGINT,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    active_order BIGINT GENERATED ALWAYS AS (IF(status IN ('PENDING','APPROVED'),order_id,NULL)) STORED,
    UNIQUE KEY uk_active_return(active_order),
    KEY idx_slots(store_id,appointment_date,start_hour,status),
    KEY idx_return_expiry(status,appointment_date,start_hour,order_id),
    FOREIGN KEY(order_id) REFERENCES rental_order(id),
    FOREIGN KEY(store_id,start_hour) REFERENCES store_time_slot(store_id,start_hour),
    FOREIGN KEY(reviewer_id) REFERENCES user_account(id),
    CHECK(status IN ('PENDING','APPROVED','CANCELLED','REJECTED','COMPLETED','EXPIRED')),
    CHECK (fee >= 0)
);

CREATE TABLE vehicle_transfer (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    vehicle_id BIGINT NOT NULL,
    from_store_id BIGINT NOT NULL,
    to_store_id BIGINT NOT NULL,
    order_id BIGINT UNIQUE,
    operator_id BIGINT NOT NULL,
    reviewer_id BIGINT,
    status VARCHAR(12) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    moved_at DATETIME(3),
    FOREIGN KEY(vehicle_id) REFERENCES vehicle(id),
    FOREIGN KEY(from_store_id) REFERENCES store(id),
    FOREIGN KEY(to_store_id) REFERENCES store(id),
    FOREIGN KEY(order_id) REFERENCES rental_order(id),
    FOREIGN KEY(operator_id) REFERENCES user_account(id),
    FOREIGN KEY(reviewer_id) REFERENCES user_account(id),
    CHECK(from_store_id <> to_store_id AND status IN ('PENDING','COMPLETED','REJECTED'))
);
