-- T21 地图选店：门店补充虚构坐标、网点类别、通用取还指引与自助能力，既有门店保持人工办理。
-- 版本号：A 时分库存 V8、A 改单续租 V9（order_change）、D 模拟支付 V10（payment_entry），本迁移使用 V11。
ALTER TABLE store
    ADD COLUMN latitude DECIMAL(9,6) NULL COMMENT '虚构网点纬度',
    ADD COLUMN longitude DECIMAL(9,6) NULL COMMENT '虚构网点经度',
    ADD COLUMN category VARCHAR(16) NOT NULL DEFAULT 'CITY' COMMENT '网点类别：城市/机场/高铁',
    ADD COLUMN self_pickup BOOLEAN NOT NULL DEFAULT FALSE COMMENT '支持自助取车',
    ADD COLUMN self_return BOOLEAN NOT NULL DEFAULT FALSE COMMENT '支持自助还车',
    ADD COLUMN directions VARCHAR(500) NULL COMMENT '通用取还指引（不含具体车位与订单信息）',
    ADD CONSTRAINT chk_store_geo CHECK (
        (latitude IS NULL AND longitude IS NULL)
        OR (latitude BETWEEN -90 AND 90 AND longitude BETWEEN -180 AND 180)),
    ADD CONSTRAINT chk_store_category CHECK (category IN ('CITY', 'AIRPORT', 'RAILWAY'));
