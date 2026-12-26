-- All instants are UTC. Rental dates represent local calendar days in Asia/Shanghai.

CREATE TABLE user_account (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `username` VARCHAR(40) NOT NULL COMMENT '用户名',
    `password_hash` VARCHAR(100) NOT NULL COMMENT '密码摘要',
    `nickname` VARCHAR(40) NOT NULL COMMENT '昵称',
    `phone` VARCHAR(24) NULL COMMENT '联系电话',
    `role` VARCHAR(12) NOT NULL COMMENT '角色',
    `status` VARCHAR(12) NOT NULL COMMENT '状态',
    `token_version` INT NOT NULL DEFAULT 0 COMMENT '会话版本',
    CHECK (`role` IN ('USER', 'ADMIN')),
    CHECK (`status` IN ('ACTIVE', 'DISABLED')),
    UNIQUE KEY uk_user_account_username (`username`),
    KEY idx_user_account_status_created_at (`status`, `created_at`),
    CHECK (token_version >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE file_asset (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `uploader_id` BIGINT NOT NULL COMMENT '上传者',
    `storage_key` VARCHAR(180) NOT NULL COMMENT '存储标识',
    `mime_type` VARCHAR(32) NOT NULL COMMENT '文件格式',
    `byte_size` INT NOT NULL COMMENT '字节数',
    `scope` VARCHAR(16) NOT NULL COMMENT '可见域',
    FOREIGN KEY (`uploader_id`) REFERENCES user_account(id),
    CHECK (`scope` IN ('VEHICLE', 'HANDOVER')),
    UNIQUE KEY uk_file_asset_storage_key (`storage_key`),
    KEY idx_file_asset_uploader_id (`uploader_id`),
    CHECK (mime_type IN ('image/png','image/jpeg')),
    CHECK (byte_size BETWEEN 1 AND 5242880)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE admin_audit (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `actor_id` BIGINT NOT NULL COMMENT '管理员',
    `action` VARCHAR(40) NOT NULL COMMENT '动作',
    `target_type` VARCHAR(32) NOT NULL COMMENT '目标类型',
    `target_id` BIGINT NOT NULL COMMENT '目标主键',
    `summary` JSON NOT NULL COMMENT '变更摘要',
    `request_id` VARCHAR(64) NOT NULL COMMENT '请求标识',
    FOREIGN KEY (`actor_id`) REFERENCES user_account(id),
    KEY idx_admin_audit_actor_id_created_at (`actor_id`, `created_at`),
    KEY idx_admin_audit_request_id (`request_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE idempotency_record (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `actor_id` BIGINT NOT NULL COMMENT '请求人',
    `route` VARCHAR(160) NOT NULL COMMENT '操作路径',
    `request_key` CHAR(36) NOT NULL COMMENT '幂等键',
    `body_digest` CHAR(64) NOT NULL COMMENT '请求摘要',
    `result_ref` VARCHAR(120) NOT NULL COMMENT '响应引用',
    `response_data` JSON NOT NULL COMMENT '请求结果',
    FOREIGN KEY (`actor_id`) REFERENCES user_account(id),
    UNIQUE KEY uk_idempotency_record_actor_id_route_request_key (`actor_id`, `route`, `request_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE vehicle (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `plate_no` VARCHAR(16) NOT NULL COMMENT '车牌号',
    `brand` VARCHAR(50) NOT NULL COMMENT '品牌',
    `model` VARCHAR(60) NOT NULL COMMENT '车型名称',
    `category` VARCHAR(24) NOT NULL COMMENT '车身类型',
    `seats` TINYINT NOT NULL COMMENT '座位数',
    `daily_price` DECIMAL(12,2) NOT NULL COMMENT '日租金',
    `status` VARCHAR(16) NOT NULL COMMENT '运营状态',
    CHECK (`status` IN ('DRAFT', 'LISTED', 'MAINTENANCE', 'OFFLINE')),
    UNIQUE KEY uk_vehicle_plate_no (`plate_no`),
    KEY idx_vehicle_status_model_daily_price (`status`, `model`, `daily_price`),
    CHECK (seats BETWEEN 1 AND 9),
    CHECK (daily_price > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE vehicle_status_history (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `vehicle_id` BIGINT NOT NULL COMMENT '车辆',
    `status` VARCHAR(16) NOT NULL COMMENT '运营状态',
    `valid_from` DATETIME(3) NOT NULL COMMENT '生效时刻',
    `valid_to` DATETIME(3) NULL COMMENT '失效时刻',
    FOREIGN KEY (`vehicle_id`) REFERENCES vehicle(id),
    UNIQUE KEY uk_vehicle_status_history_vehicle_id_valid_from (`vehicle_id`, `valid_from`),
    KEY idx_vehicle_status_history_vehicle_id_valid_to (`vehicle_id`, `valid_to`),
    CHECK (status IN ('DRAFT','LISTED','MAINTENANCE','OFFLINE')),
    CHECK (valid_to > valid_from),
    UNIQUE KEY uk_one_current ((CASE WHEN valid_to IS NULL THEN vehicle_id END))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE vehicle_image (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `vehicle_id` BIGINT NOT NULL COMMENT '车辆',
    `file_id` BIGINT NOT NULL COMMENT '资源',
    `position` SMALLINT NOT NULL COMMENT '顺序',
    FOREIGN KEY (`vehicle_id`) REFERENCES vehicle(id),
    FOREIGN KEY (`file_id`) REFERENCES file_asset(id),
    UNIQUE KEY uk_vehicle_image_vehicle_id_position (`vehicle_id`, `position`),
    UNIQUE KEY uk_vehicle_image_vehicle_id_file_id (`vehicle_id`, `file_id`),
    CHECK (`position` >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE pricing_version (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `version_no` INT NOT NULL COMMENT '版本号',
    `weekend_rate` DECIMAL(6,4) NOT NULL COMMENT '周末系数',
    `tiers` JSON NOT NULL COMMENT '阶梯折扣',
    `publisher_id` BIGINT NOT NULL COMMENT '发布者',
    FOREIGN KEY (`publisher_id`) REFERENCES user_account(id),
    UNIQUE KEY uk_pricing_version_version_no (`version_no`),
    CHECK (weekend_rate > 0),
    CHECK (version_no > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE news (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `title` VARCHAR(120) NOT NULL COMMENT '标题',
    `body` TEXT NOT NULL COMMENT '正文',
    `category` VARCHAR(16) NOT NULL COMMENT '分类',
    `status` VARCHAR(16) NOT NULL COMMENT '发布状态',
    `publish_at` DATETIME(3) NULL COMMENT '发布时间',
    `expire_at` DATETIME(3) NULL COMMENT '到期时间',
    `author_id` BIGINT NOT NULL COMMENT '发布者',
    CHECK (`category` IN ('NEWS', 'PROMOTION')),
    CHECK (`status` IN ('DRAFT', 'PUBLISHED', 'WITHDRAWN')),
    FOREIGN KEY (`author_id`) REFERENCES user_account(id),
    KEY idx_news_status_publish_at (`status`, `publish_at`),
    CHECK (status <> 'PUBLISHED' OR publish_at IS NOT NULL),
    CHECK (expire_at > publish_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE rental_order (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `order_no` VARCHAR(32) NOT NULL COMMENT '订单编号',
    `user_id` BIGINT NOT NULL COMMENT '承租人',
    `vehicle_id` BIGINT NOT NULL COMMENT '车辆',
    `pricing_id` BIGINT NOT NULL COMMENT '计价版本',
    `start_date` DATE NOT NULL COMMENT '取车日',
    `end_date` DATE NOT NULL COMMENT '归还日',
    `status` VARCHAR(16) NOT NULL COMMENT '订单状态',
    `process_id` VARCHAR(64) NULL COMMENT '流程实例',
    `vehicle_snapshot` JSON NOT NULL COMMENT '车辆快照',
    `quote_snapshot` JSON NOT NULL COMMENT '计价快照',
    `rent_amount` DECIMAL(12,2) NOT NULL COMMENT '成交租金',
    `overdue_amount` DECIMAL(12,2) NULL COMMENT '冻结补收',
    FOREIGN KEY (`user_id`) REFERENCES user_account(id),
    FOREIGN KEY (`vehicle_id`) REFERENCES vehicle(id),
    FOREIGN KEY (`pricing_id`) REFERENCES pricing_version(id),
    UNIQUE KEY uk_rental_order_order_no (`order_no`),
    UNIQUE KEY uk_rental_order_process_id (`process_id`),
    KEY idx_rental_order_vehicle_id_status_start_date_end_date (`vehicle_id`, `status`, `start_date`, `end_date`),
    KEY idx_rental_order_user_id_created_at (`user_id`, `created_at`),
    CHECK (status IN ('PENDING','APPROVED','REJECTED','CANCELLED','EXPIRED','RENTING','RETURNED','SETTLED')),
    CHECK (DATEDIFF(end_date,start_date) BETWEEN 1 AND 90),
    CHECK (rent_amount >= 0),
    CHECK (overdue_amount >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE order_event (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `order_id` BIGINT NOT NULL COMMENT '订单',
    `seq` INT NOT NULL COMMENT '单内序号',
    `action` VARCHAR(32) NOT NULL COMMENT '动作',
    `before_status` VARCHAR(16) NULL COMMENT '原状态',
    `after_status` VARCHAR(16) NOT NULL COMMENT '新状态',
    `actor_id` BIGINT NULL COMMENT '操作者',
    `actor_role` VARCHAR(12) NOT NULL COMMENT '角色',
    `reason` VARCHAR(300) NULL COMMENT '原因',
    `payload` JSON NOT NULL COMMENT '事件摘要',
    `request_id` VARCHAR(64) NOT NULL COMMENT '请求号',
    FOREIGN KEY (`order_id`) REFERENCES rental_order(id),
    FOREIGN KEY (`actor_id`) REFERENCES user_account(id),
    CHECK (`actor_role` IN ('USER', 'ADMIN', 'SYSTEM')),
    UNIQUE KEY uk_order_event_order_id_seq (`order_id`, `seq`),
    KEY idx_order_event_request_id (`request_id`),
    CHECK (seq > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE handover (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `order_id` BIGINT NOT NULL COMMENT '订单',
    `kind` VARCHAR(12) NOT NULL COMMENT '交接类型',
    `operator_id` BIGINT NOT NULL COMMENT '经办人',
    `occurred_at` DATETIME(3) NOT NULL COMMENT '实际时间',
    `mileage_km` INT NOT NULL COMMENT '里程',
    `condition_note` VARCHAR(500) NOT NULL COMMENT '车况说明',
    `model_snapshot` VARCHAR(60) NOT NULL COMMENT '车型快照',
    FOREIGN KEY (`order_id`) REFERENCES rental_order(id),
    CHECK (`kind` IN ('OUT', 'IN')),
    FOREIGN KEY (`operator_id`) REFERENCES user_account(id),
    UNIQUE KEY uk_handover_order_id_kind (`order_id`, `kind`),
    KEY idx_handover_occurred_at_kind (`occurred_at`, `kind`),
    CHECK (mileage_km >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE handover_photo (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `handover_id` BIGINT NOT NULL COMMENT '交接',
    `file_id` BIGINT NOT NULL COMMENT '照片',
    FOREIGN KEY (`handover_id`) REFERENCES handover(id),
    FOREIGN KEY (`file_id`) REFERENCES file_asset(id),
    UNIQUE KEY uk_handover_photo_handover_id_file_id (`handover_id`, `file_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE settlement (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `order_id` BIGINT NOT NULL COMMENT '订单',
    `receipt_no` VARCHAR(40) NOT NULL COMMENT '收款凭证号',
    `paid_amount` DECIMAL(12,2) NOT NULL COMMENT '已收金额',
    `paid_at` DATETIME(3) NOT NULL COMMENT '入账时间',
    `operator_id` BIGINT NOT NULL COMMENT '经办人',
    FOREIGN KEY (`order_id`) REFERENCES rental_order(id),
    FOREIGN KEY (`operator_id`) REFERENCES user_account(id),
    UNIQUE KEY uk_settlement_order_id (`order_id`),
    UNIQUE KEY uk_settlement_receipt_no (`receipt_no`),
    KEY idx_settlement_paid_at (`paid_at`),
    CHECK (paid_amount >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE notification (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `recipient_id` BIGINT NOT NULL COMMENT '收件人',
    `event_id` BIGINT NOT NULL COMMENT '事件',
    `content` VARCHAR(500) NOT NULL COMMENT '展示内容',
    `read_at` DATETIME(3) NULL COMMENT '已读时间',
    FOREIGN KEY (`recipient_id`) REFERENCES user_account(id),
    FOREIGN KEY (`event_id`) REFERENCES order_event(id),
    UNIQUE KEY uk_notification_recipient_id_event_id (`recipient_id`, `event_id`),
    KEY idx_notification_recipient_id_read_at_created_at (`recipient_id`, `read_at`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
