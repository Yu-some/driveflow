-- V31 门店经营统计（GET /admin/network）的多门店查询索引。
-- 统计接口原先对 rental_order、handover、return_appointment 做全表扫描再按门店聚合，
-- 百店、十万历史订单规模下单次约 1.7 秒。下列索引把各段改为覆盖索引范围扫，
-- 只读命中行，不改变任何统计口径与返回字段。
CREATE INDEX idx_rental_order_status_dates ON rental_order
    (status, start_date, end_date, vehicle_id, pickup_store_id, return_store_id);
CREATE INDEX idx_handover_kind_store ON handover (kind, store_id);
CREATE INDEX idx_settlement_order_paid ON settlement (order_id, paid_amount);
CREATE INDEX idx_return_appointment_day_slot ON return_appointment
    (appointment_date, start_hour, store_id, active_order);
CREATE INDEX idx_vehicle_transfer_status_route ON vehicle_transfer
    (status, from_store_id, to_store_id);
