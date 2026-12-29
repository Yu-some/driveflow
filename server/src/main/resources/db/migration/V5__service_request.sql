-- C4 在租服务请求：按提交时的约定还车店确定受理店，处理记录独立追溯，不改主订单状态。
CREATE TABLE service_request (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    store_id BIGINT NOT NULL,
    requester_id BIGINT NOT NULL,
    type VARCHAR(16) NOT NULL,
    location_note VARCHAR(300) NOT NULL,
    description VARCHAR(500) NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY idx_service_request_order(order_id,id),
    KEY idx_service_request_store(store_id,status,id),
    CONSTRAINT fk_service_request_order FOREIGN KEY(order_id) REFERENCES rental_order(id),
    CONSTRAINT fk_service_request_store FOREIGN KEY(store_id) REFERENCES store(id),
    CONSTRAINT fk_service_request_user FOREIGN KEY(requester_id) REFERENCES user_account(id),
    CHECK (type IN ('FAULT','ACCIDENT','RESCUE','SUPPORT')),
    CHECK (status IN ('SUBMITTED','ACCEPTED','CLOSED'))
);

CREATE TABLE service_request_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    request_id BIGINT NOT NULL,
    action VARCHAR(16) NOT NULL,
    operator_id BIGINT NULL,
    feedback VARCHAR(500) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_service_request_event(request_id,id),
    CONSTRAINT fk_service_request_event_request FOREIGN KEY(request_id) REFERENCES service_request(id),
    CONSTRAINT fk_service_request_event_operator FOREIGN KEY(operator_id) REFERENCES user_account(id),
    CHECK (action IN ('SUBMIT','ACCEPT','CLOSE'))
);
